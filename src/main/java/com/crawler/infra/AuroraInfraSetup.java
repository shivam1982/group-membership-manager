package com.crawler.infra;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import io.github.cdimascio.dotenv.Dotenv;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.CreateDbClusterRequest;
import software.amazon.awssdk.services.rds.model.CreateDbClusterResponse;
import software.amazon.awssdk.services.rds.model.CreateDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DbClusterAlreadyExistsException;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbInstanceAlreadyExistsException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.DeleteDbClusterRequest;
import software.amazon.awssdk.services.rds.model.DeleteDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DescribeDbClustersRequest;
import software.amazon.awssdk.services.rds.model.DescribeDbClustersResponse;
import software.amazon.awssdk.services.rds.model.DescribeDbInstancesRequest;
import software.amazon.awssdk.services.rds.model.ServerlessV2ScalingConfiguration;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.ResourceExistsException;

/**
 * Provisions Aurora Serverless v2 infrastructure for integration tests.
 *
 * Creates:
 *   - A Secrets Manager secret with DB credentials
 *   - An Aurora Serverless v2 PostgreSQL cluster with Data API enabled (uses default VPC)
 *   - A DB instance in the cluster
 *
 * Writes AURORA_RESOURCE_ARN, AURORA_SECRET_ARN, AURORA_DATABASE, and AWS creds to .env.
 *
 * Run: mvn compile exec:java -Dexec.mainClass="com.crawler.membership.AuroraInfraSetup"
 * Teardown: mvn compile exec:java -Dexec.mainClass="com.crawler.membership.AuroraInfraSetup" -Dexec.args="teardown"
 */
public class AuroraInfraSetup {

    private static final String CLUSTER_ID = "membership-test-cluster";
    private static final String INSTANCE_ID = "membership-test-instance";
    private static final String SECRET_NAME = "membership-test-db-secret";
    private static final String DB_NAME = "membership";
    private static final String DB_USER = "postgres";
    private static final String DB_PASSWORD = "MembershipTest2026!";
    private static final String ENGINE = "aurora-postgresql";
    private static final String ENGINE_VERSION = "16.4";
    private static final String ENV_FILE = ".env";

    private final RdsClient rds;
    private final SecretsManagerClient secrets;
    private final Region region;
    private final Dotenv dotenv;

    public AuroraInfraSetup() {
        this.dotenv = Dotenv.configure().ignoreIfMissing().load();

        String regionStr = dotenv.get("AWS_REGION", "us-east-1");
        this.region = Region.of(regionStr);
        System.out.println("Using AWS region: " + this.region);

        AwsCredentialsProvider credentialsProvider = resolveCredentials();

        this.rds = RdsClient.builder().region(region).credentialsProvider(credentialsProvider).build();
        this.secrets = SecretsManagerClient.builder().region(region).credentialsProvider(credentialsProvider).build();
    }

    private AwsCredentialsProvider resolveCredentials() {
        String accessKey = dotenv.get("AWS_ACCESS_KEY_ID");
        String secretKey = dotenv.get("AWS_SECRET_ACCESS_KEY");
        if (accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank()) {
            System.out.println("Using AWS credentials from .env file");
            return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey));
        }
        System.out.println("No credentials in .env, falling back to default credential chain");
        return DefaultCredentialsProvider.create();
    }

    public static void main(String[] args) {
        AuroraInfraSetup setup = new AuroraInfraSetup();
        if (args.length > 0 && "teardown".equalsIgnoreCase(args[0])) {
            setup.teardown();
        } else {
            setup.provision();
        }
    }

    // --- Provision ---

    public void provision() {
        System.out.println("Provisioning Aurora Serverless v2 infrastructure...");

        String secretArn = createSecret();
        System.out.println("Secret ARN: " + secretArn);

        String clusterArn = createCluster();
        System.out.println("Cluster ARN: " + clusterArn);

        createInstance();
        System.out.println("Instance created: " + INSTANCE_ID);

        waitForClusterAvailable();
        System.out.println("Cluster is available.");

        waitForInstanceAvailable();
        System.out.println("Instance is available.");

        writeEnvFile(clusterArn, secretArn);
        System.out.println("Wrote " + ENV_FILE);
        System.out.println("Done. You can now run the tests.");
    }

    // --- Teardown ---

    public void teardown() {
        System.out.println("Tearing down Aurora infrastructure...");

        tryDeleteInstance();
        tryDeleteCluster();
        tryDeleteSecret();

        System.out.println("Teardown complete.");
    }

    // --- Secrets Manager ---

    private String createSecret() {
        String secretString = String.format(
                "{\"username\":\"%s\",\"password\":\"%s\"}", DB_USER, DB_PASSWORD);
        try {
            CreateSecretResponse resp = secrets.createSecret(CreateSecretRequest.builder()
                    .name(SECRET_NAME)
                    .description("Credentials for membership test Aurora cluster")
                    .secretString(secretString)
                    .build());
            return resp.arn();
        } catch (ResourceExistsException e) {
            DescribeSecretResponse desc = secrets.describeSecret(DescribeSecretRequest.builder()
                    .secretId(SECRET_NAME).build());
            secrets.putSecretValue(PutSecretValueRequest.builder()
                    .secretId(SECRET_NAME)
                    .secretString(secretString)
                    .build());
            return desc.arn();
        }
    }

    // --- Aurora Cluster & Instance ---

    private String createCluster() {
        try {
            CreateDbClusterResponse resp = rds.createDBCluster(CreateDbClusterRequest.builder()
                    .dbClusterIdentifier(CLUSTER_ID)
                    .engine(ENGINE)
                    .engineVersion(ENGINE_VERSION)
                    .masterUsername(DB_USER)
                    .masterUserPassword(DB_PASSWORD)
                    .databaseName(DB_NAME)
                    .enableHttpEndpoint(true)
                    .serverlessV2ScalingConfiguration(ServerlessV2ScalingConfiguration.builder()
                            .minCapacity(0.5)
                            .maxCapacity(2.0)
                            .build())
                    .storageEncrypted(true)
                    .build());
            return resp.dbCluster().dbClusterArn();
        } catch (DbClusterAlreadyExistsException e) {
            DescribeDbClustersResponse desc = rds.describeDBClusters(DescribeDbClustersRequest.builder()
                    .dbClusterIdentifier(CLUSTER_ID).build());
            return desc.dbClusters().get(0).dbClusterArn();
        }
    }

    private void createInstance() {
        try {
            rds.createDBInstance(CreateDbInstanceRequest.builder()
                    .dbInstanceIdentifier(INSTANCE_ID)
                    .dbClusterIdentifier(CLUSTER_ID)
                    .dbInstanceClass("db.serverless")
                    .engine(ENGINE)
                    .build());
        } catch (DbInstanceAlreadyExistsException e) {
            System.out.println("Instance already exists, skipping creation.");
        }
    }

    private void waitForClusterAvailable() {
        System.out.println("Waiting for cluster to become available (this may take several minutes)...");
        int maxAttempts = 60;
        for (int i = 0; i < maxAttempts; i++) {
            DescribeDbClustersResponse resp = rds.describeDBClusters(DescribeDbClustersRequest.builder()
                    .dbClusterIdentifier(CLUSTER_ID).build());
            String status = resp.dbClusters().get(0).status();
            System.out.printf("  Attempt %d/%d - Status: %s%n", i + 1, maxAttempts, status);
            if ("available".equals(status)) {
                return;
            }
            try {
                Thread.sleep(Duration.ofSeconds(30).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for cluster", e);
            }
        }
        throw new RuntimeException("Cluster did not become available within timeout");
    }

    private void waitForInstanceAvailable() {
        System.out.println("Waiting for DB instance to become available...");
        int maxAttempts = 60;
        for (int i = 0; i < maxAttempts; i++) {
            try {
                var resp = rds.describeDBInstances(DescribeDbInstancesRequest.builder()
                        .dbInstanceIdentifier(INSTANCE_ID).build());
                String status = resp.dbInstances().get(0).dbInstanceStatus();
                System.out.printf("  Attempt %d/%d - Instance status: %s%n", i + 1, maxAttempts, status);
                if ("available".equals(status)) {
                    return;
                }
            } catch (DbInstanceNotFoundException e) {
                System.out.printf("  Attempt %d/%d - Instance not found yet%n", i + 1, maxAttempts);
            }
            try {
                Thread.sleep(Duration.ofSeconds(30).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for instance", e);
            }
        }
        throw new RuntimeException("Instance did not become available within timeout");
    }

    // --- .env File ---

    private void writeEnvFile(String clusterArn, String secretArn) {
        // Preserve existing AWS credentials from the current .env
        String accessKey = dotenv.get("AWS_ACCESS_KEY_ID", "");
        String secretKey = dotenv.get("AWS_SECRET_ACCESS_KEY", "");

        String content = String.join("\n",
                "AWS_ACCESS_KEY_ID=" + accessKey,
                "AWS_SECRET_ACCESS_KEY=" + secretKey,
                "AWS_REGION=" + region.id(),
                "AURORA_RESOURCE_ARN=" + clusterArn,
                "AURORA_SECRET_ARN=" + secretArn,
                "AURORA_DATABASE=" + DB_NAME,
                "");
        try {
            Files.writeString(Path.of(ENV_FILE), content);
        } catch (IOException e) {
            throw new RuntimeException("Failed to write " + ENV_FILE, e);
        }
    }

    // --- Teardown Helpers ---

    private void tryDeleteInstance() {
        try {
            rds.deleteDBInstance(DeleteDbInstanceRequest.builder()
                    .dbInstanceIdentifier(INSTANCE_ID)
                    .skipFinalSnapshot(true)
                    .build());
            System.out.println("Deleting instance " + INSTANCE_ID + "...");
            waitForInstanceDeleted();
        } catch (DbInstanceNotFoundException e) {
            System.out.println("Instance not found, skipping.");
        }
    }

    private void waitForInstanceDeleted() {
        for (int i = 0; i < 60; i++) {
            try {
                rds.describeDBInstances(DescribeDbInstancesRequest.builder()
                        .dbInstanceIdentifier(INSTANCE_ID).build());
                System.out.printf("  Waiting for instance deletion... (%d)%n", i + 1);
                Thread.sleep(15_000);
            } catch (DbInstanceNotFoundException e) {
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void tryDeleteCluster() {
        try {
            rds.deleteDBCluster(DeleteDbClusterRequest.builder()
                    .dbClusterIdentifier(CLUSTER_ID)
                    .skipFinalSnapshot(true)
                    .build());
            System.out.println("Deleted cluster " + CLUSTER_ID);
        } catch (DbClusterNotFoundException e) {
            System.out.println("Cluster not found, skipping.");
        }
    }

    private void tryDeleteSecret() {
        try {
            secrets.deleteSecret(DeleteSecretRequest.builder()
                    .secretId(SECRET_NAME)
                    .forceDeleteWithoutRecovery(true)
                    .build());
            System.out.println("Deleted secret " + SECRET_NAME);
        } catch (software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException e) {
            System.out.println("Secret not found, skipping.");
        }
    }
}
