package com.crawler.membership;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import software.amazon.awssdk.services.rdsdata.RdsDataClient;
import software.amazon.awssdk.services.rdsdata.model.BatchExecuteStatementRequest;
import software.amazon.awssdk.services.rdsdata.model.ExecuteStatementRequest;
import software.amazon.awssdk.services.rdsdata.model.ExecuteStatementResponse;
import software.amazon.awssdk.services.rdsdata.model.Field;
import software.amazon.awssdk.services.rdsdata.model.SqlParameter;

/**
 * DAO for managing group memberships using Aurora Serverless v2 via the Data API.
 * 
 * Table schema:
 *   group_name  VARCHAR(255)  - the parent group
 *   member      VARCHAR(255)  - the child (user or nested group)
 *   member_type VARCHAR(10)   - 'USER' or 'GROUP'
 *   PRIMARY KEY (group_name, member)
 *   INDEX on (member) for reverse lookups
 *
 * Uses PostgreSQL recursive CTEs with cycle detection for transitive membership resolution.
 */
public class GroupMembershipDAO {

    private final RdsDataClient rdsDataClient;
    private final String resourceArn;
    private final String secretArn;
    private final String database;

    public GroupMembershipDAO(RdsDataClient rdsDataClient, String resourceArn, String secretArn, String database) {
        this.rdsDataClient = rdsDataClient;
        this.resourceArn = resourceArn;
        this.secretArn = secretArn;
        this.database = database;
    }

    // --- Schema Management ---

    public void createTable() {
        executeSql("""
            CREATE TABLE IF NOT EXISTS group_membership (
                group_name  VARCHAR(255) NOT NULL,
                member      VARCHAR(255) NOT NULL,
                member_type VARCHAR(10)  NOT NULL CHECK (member_type IN ('USER', 'GROUP')),
                PRIMARY KEY (group_name, member)
            )
            """);
        executeSql("""
            CREATE INDEX IF NOT EXISTS idx_group_membership_member
            ON group_membership (member)
            """);
    }

    public void dropTable() {
        executeSql("DROP TABLE IF EXISTS group_membership");
    }

    public void truncateTable() {
        // Use a transaction to ensure DELETE is fully committed before returning
        var txn = rdsDataClient.beginTransaction(software.amazon.awssdk.services.rdsdata.model.BeginTransactionRequest.builder()
            .resourceArn(resourceArn)
            .secretArn(secretArn)
            .database(database)
            .build());
        rdsDataClient.executeStatement(ExecuteStatementRequest.builder()
            .resourceArn(resourceArn)
            .secretArn(secretArn)
            .database(database)
            .sql("DELETE FROM group_membership")
            .transactionId(txn.transactionId())
            .build());
        rdsDataClient.commitTransaction(software.amazon.awssdk.services.rdsdata.model.CommitTransactionRequest.builder()
            .resourceArn(resourceArn)
            .secretArn(secretArn)
            .transactionId(txn.transactionId())
            .build());
    }

    // --- CRUD Operations ---

    /**
     * Insert a single membership edge.
     */
    public void addMembership(String groupName, String member, MemberType memberType) {
        executeStatement(
            "INSERT INTO group_membership (group_name, member, member_type) VALUES (:group, :member, :type) "
                + "ON CONFLICT (group_name, member) DO UPDATE SET member_type = :type",
            List.of(
                param("group", groupName),
                param("member", member),
                param("type", memberType.name())
            )
        );
    }

    /**
     * Batch insert membership edges. Uses individual inserts via Data API
     * (Data API doesn't support multi-row batch natively, but we batch the calls).
     */
    public void addMemberships(List<MembershipEdge> edges) {
        if (edges.isEmpty()) return;

        // Build batch of parameterized statements
        List<List<SqlParameter>> paramSets = edges.stream()
            .map(e -> List.of(
                param("group", e.groupName()),
                param("member", e.member()),
                param("type", e.memberType().name())
            ))
            .collect(Collectors.toList());

        batchExecuteStatement(
            "INSERT INTO group_membership (group_name, member, member_type) VALUES (:group, :member, :type) "
                + "ON CONFLICT (group_name, member) DO UPDATE SET member_type = :type",
            paramSets
        );
    }

    /**
     * Remove a specific membership edge.
     */
    public void removeMembership(String groupName, String member) {
        executeStatement(
            "DELETE FROM group_membership WHERE group_name = :group AND member = :member",
            List.of(param("group", groupName), param("member", member))
        );
    }

    /**
     * Remove all members from a group.
     */
    public void removeAllMembers(String groupName) {
        executeStatement(
            "DELETE FROM group_membership WHERE group_name = :group",
            List.of(param("group", groupName))
        );
    }

    /**
     * Get direct members of a group.
     */
    public List<MembershipEdge> getDirectMembers(String groupName) {
        ExecuteStatementResponse response = executeStatement(
            "SELECT group_name, member, member_type FROM group_membership WHERE group_name = :group",
            List.of(param("group", groupName))
        );
        return mapToEdges(response);
    }

    /**
     * Get direct group memberships for a member (user or group).
     */
    public List<String> getDirectGroupsForMember(String member) {
        ExecuteStatementResponse response = executeStatement(
            "SELECT group_name FROM group_membership WHERE member = :member",
            List.of(param("member", member))
        );
        return response.records().stream()
            .map(row -> row.get(0).stringValue())
            .collect(Collectors.toList());
    }

    /**
     * Update a membership's type (e.g., reclassify a member from USER to GROUP).
     */
    public void updateMembershipType(String groupName, String member, MemberType newType) {
        executeStatement(
            "UPDATE group_membership SET member_type = :type WHERE group_name = :group AND member = :member",
            List.of(
                param("group", groupName),
                param("member", member),
                param("type", newType.name())
            )
        );
    }

    /**
     * Move a member from one group to another.
     */
    public void moveMember(String member, String fromGroup, String toGroup) {
        removeMembership(fromGroup, member);
        MemberType type = member.startsWith("group_") ? MemberType.GROUP : MemberType.USER;
        addMembership(toGroup, member, type);
    }

    // --- Transitive Membership Resolution ---

    /**
     * Resolve all transitive group memberships for a user using a recursive CTE.
     * Handles cyclic memberships via PostgreSQL's CYCLE detection.
     */
    public Set<String> resolveTransitiveMemberships(String member) {
        ExecuteStatementResponse response = executeStatement(
            """
            WITH RECURSIVE user_groups AS (
                SELECT group_name, ARRAY[group_name]::VARCHAR[] AS path, false AS is_cycle
                FROM group_membership
                WHERE member = :member

                UNION ALL

                SELECT gm.group_name, ug.path || gm.group_name, gm.group_name = ANY(ug.path)
                FROM group_membership gm
                INNER JOIN user_groups ug ON gm.member = ug.group_name
                WHERE NOT ug.is_cycle
            )
            SELECT DISTINCT group_name FROM user_groups WHERE NOT is_cycle
            """,
            List.of(param("member", member))
        );

        return response.records().stream()
            .map(row -> row.get(0).stringValue())
            .collect(Collectors.toSet());
    }

    /**
     * Resolve all transitive members (users only) of a group.
     */
    public Set<String> resolveAllUsersInGroup(String groupName) {
        ExecuteStatementResponse response = executeStatement(
            """
            WITH RECURSIVE group_members_recursive AS (
                SELECT member, member_type, ARRAY[group_name]::VARCHAR[] AS path, false AS is_cycle
                FROM group_membership
                WHERE group_name = :group

                UNION ALL

                SELECT gm.member, gm.member_type, gmr.path || gm.group_name, gm.group_name = ANY(gmr.path)
                FROM group_membership gm
                INNER JOIN group_members_recursive gmr ON gm.group_name = gmr.member
                WHERE gmr.member_type = 'GROUP' AND NOT gmr.is_cycle
            )
            SELECT DISTINCT member FROM group_members_recursive
            WHERE member_type = 'USER' AND NOT is_cycle
            """,
            List.of(param("group", groupName))
        );

        return response.records().stream()
            .map(row -> row.get(0).stringValue())
            .collect(Collectors.toSet());
    }

    /**
     * Get total row count in the table.
     */
    public long getRowCount() {
        ExecuteStatementResponse response = executeSql("SELECT COUNT(*) FROM group_membership");
        return response.records().get(0).get(0).longValue();
    }

    // --- Internal Helpers ---

    private ExecuteStatementResponse executeSql(String sql) {
        return rdsDataClient.executeStatement(ExecuteStatementRequest.builder()
            .resourceArn(resourceArn)
            .secretArn(secretArn)
            .database(database)
            .sql(sql)
            .build());
    }

    private ExecuteStatementResponse executeStatement(String sql, List<SqlParameter> params) {
        return rdsDataClient.executeStatement(ExecuteStatementRequest.builder()
            .resourceArn(resourceArn)
            .secretArn(secretArn)
            .database(database)
            .sql(sql)
            .parameters(params)
            .build());
    }

    private void batchExecuteStatement(String sql, List<List<SqlParameter>> paramSets) {
        // Data API batch limit is 1000 parameter sets per call
        int batchSize = 1000;
        for (int i = 0; i < paramSets.size(); i += batchSize) {
            List<List<SqlParameter>> batch = paramSets.subList(i, Math.min(i + batchSize, paramSets.size()));
            rdsDataClient.batchExecuteStatement(BatchExecuteStatementRequest.builder()
                .resourceArn(resourceArn)
                .secretArn(secretArn)
                .database(database)
                .sql(sql)
                .parameterSets(batch)
                .build());
        }
    }

    private SqlParameter param(String name, String value) {
        return SqlParameter.builder()
            .name(name)
            .value(Field.builder().stringValue(value).build())
            .build();
    }

    private List<MembershipEdge> mapToEdges(ExecuteStatementResponse response) {
        return response.records().stream()
            .map(row -> new MembershipEdge(
                row.get(0).stringValue(),
                row.get(1).stringValue(),
                MemberType.valueOf(row.get(2).stringValue())
            ))
            .collect(Collectors.toList());
    }
}
