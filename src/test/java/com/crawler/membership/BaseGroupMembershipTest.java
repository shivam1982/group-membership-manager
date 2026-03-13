package com.crawler.membership;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import io.github.cdimascio.dotenv.Dotenv;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rdsdata.RdsDataClient;

/**
 * Base test class that sets up the DAO connected to Aurora Serverless v2 via Data API.
 *
 * Configuration is loaded from a .env file at the project root, falling back to
 * system environment variables.
 *
 * Required variables:
 *   AURORA_RESOURCE_ARN - the ARN of the Aurora Serverless v2 cluster
 *   AURORA_SECRET_ARN   - the ARN of the Secrets Manager secret for DB credentials
 *   AURORA_DATABASE     - the database name (default: "membership")
 *
 * The Data API must be enabled on the Aurora cluster.
 */
public abstract class BaseGroupMembershipTest {

    protected static GroupMembershipDAO dao;
    protected static Dotenv dotenv;

    @BeforeAll
    static void initDao() {
        // Load .env from project root (Maven sets user.dir to project root)
        dotenv = Dotenv.configure()
                .ignoreIfMissing()
                .load();

        String resourceArn = requireEnv("AURORA_RESOURCE_ARN");
        String secretArn = requireEnv("AURORA_SECRET_ARN");
        String database = getEnvOrDefault("AURORA_DATABASE", "membership");
        String regionStr = getEnvOrDefault("AWS_REGION", "us-east-1");

        AwsCredentialsProvider credentialsProvider;
        String accessKey = getEnv("AWS_ACCESS_KEY_ID");
        String secretKey = getEnv("AWS_SECRET_ACCESS_KEY");
        if (accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank()) {
            credentialsProvider = StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(accessKey, secretKey));
        } else {
            credentialsProvider = DefaultCredentialsProvider.create();
        }

        RdsDataClient client = RdsDataClient.builder()
                .region(Region.of(regionStr))
                .credentialsProvider(credentialsProvider)
                .build();
        dao = new GroupMembershipDAO(client, resourceArn, secretArn, database);
        dao.createTable();
    }

    @BeforeEach
    void cleanTable() {
        dao.truncateTable();
        // Data API commits can be async — verify the table is actually empty
        for (int attempt = 0; attempt < 10; attempt++) {
            if (dao.getRowCount() == 0) return;
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        throw new RuntimeException("Table not empty after truncate — Data API commit lag");
    }

    protected static String getEnv(String name) {
        return dotenv.get(name);
    }

    protected static String getEnvOrDefault(String name, String defaultValue) {
        String value = dotenv.get(name);
        return (value != null && !value.isBlank()) ? value : defaultValue;
    }

    private static String requireEnv(String name) {
        String value = dotenv.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                "Variable " + name + " is required. "
                + "Run AuroraInfraSetup first to provision the infrastructure and generate the .env file.");
        }
        return value;
    }
}
