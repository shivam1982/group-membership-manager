# Group Membership Manager

A Java library for managing hierarchical group memberships backed by Aurora Serverless v2 (PostgreSQL) via the Data API.

Supports users belonging to groups, groups nested within groups, and transitive membership resolution using recursive CTEs with cycle detection.

## Prerequisites

- Java 23
- Maven 3.8+
- AWS account with credentials configured

## Project Structure

```
com.crawler.membership   - Core library (DAO, model)
com.crawler.infra        - Aurora infrastructure provisioning
```

## Setup

1. Copy your AWS credentials into `.env`:

```
AWS_ACCESS_KEY_ID=<your-key>
AWS_SECRET_ACCESS_KEY=<your-secret>
AWS_REGION=us-east-1
```

2. Provision the Aurora cluster:

```bash
mvn compile exec:java -Dexec.mainClass="com.crawler.infra.AuroraInfraSetup"
```

This creates the Secrets Manager secret, Aurora Serverless v2 cluster, and DB instance, then writes the ARNs back to `.env`.

3. To tear down:

```bash
mvn compile exec:java -Dexec.mainClass="com.crawler.infra.AuroraInfraSetup" -Dexec.args="teardown"
```

## Running Tests

```bash
# Simple CRUD and membership tests
mvn test -Dtest="com.crawler.membership.SimpleGroupMembershipTest"

# Complex nesting and edge case tests
mvn test -Dtest="com.crawler.membership.ComplexGroupMembershipTest"

# Scale test (~1.5M edges, takes ~30-40 min)
mvn test -Dtest="com.crawler.membership.ScaleGroupMembershipTest"
```

## Data Model

| Column      | Type         | Description                  |
|-------------|--------------|------------------------------|
| group_name  | VARCHAR(255) | Parent group                 |
| member      | VARCHAR(255) | Child (user or nested group) |
| member_type | VARCHAR(10)  | `USER` or `GROUP`            |

Primary key: `(group_name, member)`. Index on `member` for reverse lookups.
