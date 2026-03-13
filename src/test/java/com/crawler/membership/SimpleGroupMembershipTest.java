package com.crawler.membership;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests basic CRUD operations and simple nested membership resolution.
 */
class SimpleGroupMembershipTest extends BaseGroupMembershipTest {

    // --- Insert Tests ---

    @Test
    void testInsertSingleUserMembership() {
        dao.addMembership("engineering", "user1", MemberType.USER);

        List<MembershipEdge> members = dao.getDirectMembers("engineering");
        assertEquals(1, members.size());
        assertEquals("user1", members.get(0).member());
        assertEquals(MemberType.USER, members.get(0).memberType());
    }

    @Test
    void testInsertNestedGroupMembership() {
        dao.addMembership("engineering", "backend-team", MemberType.GROUP);
        dao.addMembership("backend-team", "user1", MemberType.USER);
        dao.addMembership("backend-team", "user2", MemberType.USER);

        List<MembershipEdge> engMembers = dao.getDirectMembers("engineering");
        assertEquals(1, engMembers.size());
        assertEquals(MemberType.GROUP, engMembers.get(0).memberType());

        List<MembershipEdge> backendMembers = dao.getDirectMembers("backend-team");
        assertEquals(2, backendMembers.size());
    }

    @Test
    void testInsertMultipleMembershipsForUser() {
        dao.addMembership("engineering", "user1", MemberType.USER);
        dao.addMembership("design", "user1", MemberType.USER);

        List<String> groups = dao.getDirectGroupsForMember("user1");
        assertEquals(2, groups.size());
        assertTrue(groups.containsAll(List.of("engineering", "design")));
    }

    @Test
    void testUpsertOnDuplicateKey() {
        dao.addMembership("engineering", "user1", MemberType.USER);
        dao.addMembership("engineering", "user1", MemberType.GROUP); // upsert changes type

        List<MembershipEdge> members = dao.getDirectMembers("engineering");
        assertEquals(1, members.size());
        assertEquals(MemberType.GROUP, members.get(0).memberType());
    }

    @Test
    void testBatchInsert() {
        List<MembershipEdge> edges = List.of(
            new MembershipEdge("team-a", "user1", MemberType.USER),
            new MembershipEdge("team-a", "user2", MemberType.USER),
            new MembershipEdge("team-a", "team-b", MemberType.GROUP),
            new MembershipEdge("team-b", "user3", MemberType.USER)
        );
        dao.addMemberships(edges);

        assertEquals(3, dao.getDirectMembers("team-a").size());
        assertEquals(1, dao.getDirectMembers("team-b").size());
    }

    // --- Update Tests ---

    @Test
    void testUpdateMembershipType() {
        dao.addMembership("engineering", "team-x", MemberType.USER);
        dao.updateMembershipType("engineering", "team-x", MemberType.GROUP);

        List<MembershipEdge> members = dao.getDirectMembers("engineering");
        assertEquals(MemberType.GROUP, members.get(0).memberType());
    }

    @Test
    void testMoveMemberBetweenGroups() {
        dao.addMembership("team-a", "user1", MemberType.USER);
        dao.moveMember("user1", "team-a", "team-b");

        assertTrue(dao.getDirectMembers("team-a").isEmpty());
        assertEquals(1, dao.getDirectMembers("team-b").size());
        assertEquals("user1", dao.getDirectMembers("team-b").get(0).member());
    }

    // --- Delete Tests ---

    @Test
    void testRemoveSingleMembership() {
        dao.addMembership("engineering", "user1", MemberType.USER);
        dao.addMembership("engineering", "user2", MemberType.USER);
        dao.removeMembership("engineering", "user1");

        List<MembershipEdge> members = dao.getDirectMembers("engineering");
        assertEquals(1, members.size());
        assertEquals("user2", members.get(0).member());
    }

    @Test
    void testRemoveAllMembersFromGroup() {
        dao.addMembership("engineering", "user1", MemberType.USER);
        dao.addMembership("engineering", "user2", MemberType.USER);
        dao.addMembership("engineering", "backend", MemberType.GROUP);
        dao.removeAllMembers("engineering");

        assertTrue(dao.getDirectMembers("engineering").isEmpty());
    }

    @Test
    void testRemoveNonExistentMembership() {
        // Should not throw
        assertDoesNotThrow(() -> dao.removeMembership("nonexistent", "nobody"));
    }

    // --- Get / Query Tests ---

    @Test
    void testGetDirectGroupsForUser() {
        dao.addMembership("group-a", "user1", MemberType.USER);
        dao.addMembership("group-b", "user1", MemberType.USER);
        dao.addMembership("group-c", "user2", MemberType.USER);

        List<String> groups = dao.getDirectGroupsForMember("user1");
        assertEquals(2, groups.size());
        assertTrue(groups.containsAll(List.of("group-a", "group-b")));
    }

    @Test
    void testResolveSimpleTransitiveMembership() {
        // user1 -> backend -> engineering
        dao.addMembership("backend", "user1", MemberType.USER);
        dao.addMembership("engineering", "backend", MemberType.GROUP);

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("backend", "engineering"), memberships);
    }

    @Test
    void testResolveDeepNesting() {
        // user1 -> level1 -> level2 -> level3 -> level4
        dao.addMembership("level1", "user1", MemberType.USER);
        dao.addMembership("level2", "level1", MemberType.GROUP);
        dao.addMembership("level3", "level2", MemberType.GROUP);
        dao.addMembership("level4", "level3", MemberType.GROUP);

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("level1", "level2", "level3", "level4"), memberships);
    }

    @Test
    void testResolveAllUsersInGroup() {
        dao.addMembership("engineering", "backend", MemberType.GROUP);
        dao.addMembership("backend", "user1", MemberType.USER);
        dao.addMembership("backend", "user2", MemberType.USER);
        dao.addMembership("engineering", "frontend", MemberType.GROUP);
        dao.addMembership("frontend", "user3", MemberType.USER);

        Set<String> users = dao.resolveAllUsersInGroup("engineering");
        assertEquals(Set.of("user1", "user2", "user3"), users);
    }

    @Test
    void testRowCount() {
        dao.addMembership("g1", "u1", MemberType.USER);
        dao.addMembership("g1", "u2", MemberType.USER);
        dao.addMembership("g2", "u3", MemberType.USER);

        assertEquals(3, dao.getRowCount());
    }
}
