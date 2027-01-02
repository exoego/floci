package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.ACCOUNT_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A table of another account named by its ARN, which the caller's policies and the table's own policy decide. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbOtherAccountTableEnforcementIntegrationTest {

    private static final String OWNER = "111111111111";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void itemCallsReachTheTableWhereBothPoliciesAllow() {
        String arn = ownersTable();
        User user = userWith(allow(arn, ""));
        grant(arn, user);

        try (DynamoDbClient caller = user.client()) {
            caller.putItem(r -> r.tableName(arn).item(item("a")));
            caller.transactWriteItems(r -> r.transactItems(w -> w.put(p -> p.tableName(arn).item(item("b")))));
            assertTrue(caller.getItem(r -> r.tableName(arn).key(item("a"))).hasItem());
            assertEquals(1, caller.query(r -> r.tableName(arn).keyConditionExpression("pk = :pk")
                    .expressionAttributeValues(Map.of(":pk", text("b")))).count());
            assertEquals(1, caller.batchGetItem(r -> r.requestItems(Map.of(arn,
                    keys(item("a"))))).responses().get(arn).size());
            assertEquals(2, caller.scan(r -> r.tableName(arn)).count());
        }
    }

    @Test
    void aTableWithoutAPolicyForTheCallerIsRefused() {
        String arn = ownersTable();
        User user = userWith(allow(arn, ""));

        try (DynamoDbClient caller = user.client()) {
            String refusal = refusal(() -> caller.putItem(r -> r.tableName(arn).item(item("a"))));

            assertTrue(refusal.endsWith("because no resource-based policy allows the dynamodb:PutItem action"), refusal);
        }
    }

    @Test
    void aTableTheOtherAccountDoesNotHaveIsRefusedBeforeTheCallersPolicies() {
        String arn = tableArn("missing-" + UUID.randomUUID());
        User user = userWith(allow("arn:aws:dynamodb:*:*:table/none", ""));

        try (DynamoDbClient caller = user.client()) {
            assertEquals("The caller is not authorized to access the specified resource.",
                    refusal(() -> caller.putItem(r -> r.tableName(arn).item(item("a")))));
        }
    }

    @Test
    void anArnOfAnotherPartitionIsReportedBeforeTheAccount() {
        String arn = tableArn("missing-" + UUID.randomUUID()).replace("arn:aws:", "arn:aws-cn:");
        User user = userWith(allow("*", ""));

        try (DynamoDbClient caller = user.client()) {
            DynamoDbException refused = assertThrows(DynamoDbException.class,
                    () -> caller.putItem(r -> r.tableName(arn).item(item("a"))));

            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            assertEquals("1 validation error detected: Value '" + arn
                    + "' at 'tableName' failed to satisfy constraint: Invalid AWS partition",
                    refused.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void leadingKeysAreReadByTheKeyOfThatTable() {
        String arn = ownersTable();
        String name = arn.substring(arn.indexOf('/') + 1);
        createTable(ACCOUNT_ID, name, "other");
        User user = userWith(allow(arn, ",\"Condition\":{\"ForAllValues:StringEquals\":{\"dynamodb:LeadingKeys\":[\"a\"]},"
                + "\"Null\":{\"dynamodb:LeadingKeys\":\"false\"}}"));
        grant(arn, user);

        try (DynamoDbClient caller = user.client()) {
            caller.putItem(r -> r.tableName(arn).item(item("a")));
            String refusal = refusal(() -> caller.putItem(r -> r.tableName(arn).item(item("b"))));

            assertTrue(refusal.endsWith("because no identity-based policy allows the dynamodb:PutItem action"), refusal);
        }
    }

    private static String refusal(Runnable call) {
        DynamoDbException refused = assertThrows(DynamoDbException.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        return refused.awsErrorDetails().errorMessage();
    }

    private User userWith(String statement) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "other-account", statement);
    }

    private static String allow(String resource, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:*\",\"Resource\":\"" + resource + "\"" + condition + "}";
    }

    private void grant(String arn, User user) {
        try (DynamoDbClient owner = client(OWNER)) {
            owner.putResourcePolicy(r -> r.resourceArn(arn).policy("{\"Version\":\"2012-10-17\",\"Statement\":[{"
                    + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_ID + ":user/"
                    + user.name() + "\"},\"Action\":\"dynamodb:*\",\"Resource\":\"" + arn + "\"}]}"));
        }
    }

    private String ownersTable() {
        String name = "other-account-" + UUID.randomUUID();
        createTable(OWNER, name, "pk");
        return tableArn(name);
    }

    private void createTable(String account, String name, String key) {
        try (DynamoDbClient client = client(account)) {
            client.createTable(r -> r.tableName(name).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName(key).attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName(key).keyType(KeyType.HASH)));
        }
        cleanup.register(() -> {
            try (DynamoDbClient client = client(account)) {
                client.deleteTable(r -> r.tableName(name));
            }
        });
    }

    private static DynamoDbClient client(String account) {
        return AwsTestClients.create(DynamoDbClient.builder(), account, Region.US_EAST_1, baseUri);
    }

    private static String tableArn(String name) {
        return "arn:aws:dynamodb:us-east-1:" + OWNER + ":table/" + name;
    }

    private static Map<String, AttributeValue> item(String key) {
        return Map.of("pk", text(key));
    }

    private static AttributeValue text(String value) {
        return AttributeValue.fromS(value);
    }

    private static KeysAndAttributes keys(Map<String, AttributeValue> key) {
        return KeysAndAttributes.builder().keys(key).build();
    }
}
