package com.crawler.membership;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests complex scenarios: cyclic memberships, diamond inheritance,
 * dynamic restructuring, and multi-path resolution.
 */
class ComplexGroupMembershipTest extends BaseGroupMembershipTest {

    @Test
    void testCyclicMembership() {
        // groupA -> groupB -> groupC -> groupA (cycle)
        dao.addMembership("groupA", "groupB", MemberType.GROUP);
        dao.addMembership("groupB", "groupC", MemberType.GROUP);
        dao.addMembership("groupC", "groupA", MemberType.GROUP);
        // user1 is in groupA
        dao.addMembership("groupA", "user1", MemberType.USER);

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        // user1 should see all three groups despite the cycle
        assertEquals(Set.of("groupA", "groupB", "groupC"), memberships);
    }

    @Test
    void testDiamondInheritance() {
        //         org
        //        /   \
        //   teamA     teamB
        //        \   /
        //       subTeam
        //          |
        //        user1
        dao.addMembership("subTeam", "user1", MemberType.USER);
        dao.addMembership("teamA", "subTeam", MemberType.GROUP);
        dao.addMembership("teamB", "subTeam", MemberType.GROUP);
        dao.addMembership("org", "teamA", MemberType.GROUP);
        dao.addMembership("org", "teamB", MemberType.GROUP);

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("subTeam", "teamA", "teamB", "org"), memberships);
    }

    @Test
    void testRestructureNestedGroups() {
        // Initial: user1 -> backend -> engineering
        dao.addMembership("backend", "user1", MemberType.USER);
        dao.addMembership("engineering", "backend", MemberType.GROUP);

        Set<String> before = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("backend", "engineering"), before);

        // Restructure: move backend under platform instead of engineering
        dao.removeMembership("engineering", "backend");
        dao.addMembership("platform", "backend", MemberType.GROUP);

        Set<String> after = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("backend", "platform"), after);
        assertFalse(after.contains("engineering"));
    }

    @Test
    void testInsertNewIntermediateGroup() {
        // Initial: user1 -> teamA -> org
        dao.addMembership("teamA", "user1", MemberType.USER);
        dao.addMembership("org", "teamA", MemberType.GROUP);

        // Insert division between teamA and org
        dao.removeMembership("org", "teamA");
        dao.addMembership("division", "teamA", MemberType.GROUP);
        dao.addMembership("org", "division", MemberType.GROUP);

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("teamA", "division", "org"), memberships);
    }

    @Test
    void testRemoveIntermediateGroupBreaksChain() {
        // user1 -> subTeam -> team -> org
        dao.addMembership("subTeam", "user1", MemberType.USER);
        dao.addMembership("team", "subTeam", MemberType.GROUP);
        dao.addMembership("org", "team", MemberType.GROUP);

        // Remove the intermediate link
        dao.removeMembership("team", "subTeam");

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        // user1 only sees subTeam now, chain to team/org is broken
        assertEquals(Set.of("subTeam"), memberships);
    }

    @Test
    void testMergeGroupsConsolidatesMembers() {
        // teamA has user1, user2; teamB has user3, user4
        dao.addMembership("teamA", "user1", MemberType.USER);
        dao.addMembership("teamA", "user2", MemberType.USER);
        dao.addMembership("teamB", "user3", MemberType.USER);
        dao.addMembership("teamB", "user4", MemberType.USER);
        dao.addMembership("org", "teamA", MemberType.GROUP);
        dao.addMembership("org", "teamB", MemberType.GROUP);

        // Merge: move teamB members into teamA, remove teamB
        dao.addMembership("teamA", "user3", MemberType.USER);
        dao.addMembership("teamA", "user4", MemberType.USER);
        dao.removeAllMembers("teamB");
        dao.removeMembership("org", "teamB");

        Set<String> orgUsers = dao.resolveAllUsersInGroup("org");
        assertEquals(Set.of("user1", "user2", "user3", "user4"), orgUsers);

        // teamB should have no members
        assertTrue(dao.getDirectMembers("teamB").isEmpty());
    }

    @Test
    void testMultiplePathsToSameGroup() {
        // user1 is in both pathA and pathB, both lead to org
        dao.addMembership("pathA", "user1", MemberType.USER);
        dao.addMembership("pathB", "user1", MemberType.USER);
        dao.addMembership("org", "pathA", MemberType.GROUP);
        dao.addMembership("org", "pathB", MemberType.GROUP);

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        // org should appear only once
        assertEquals(Set.of("pathA", "pathB", "org"), memberships);
    }

    @Test
    void testDeepCycleWithBranching() {
        // Complex cycle: A -> B -> C -> D -> B (cycle at B)
        // Plus branch: C -> E (no cycle)
        dao.addMembership("A", "user1", MemberType.USER);
        dao.addMembership("B", "A", MemberType.GROUP);
        dao.addMembership("C", "B", MemberType.GROUP);
        dao.addMembership("D", "C", MemberType.GROUP);
        dao.addMembership("B", "D", MemberType.GROUP); // creates cycle D->B
        dao.addMembership("E", "C", MemberType.GROUP);  // branch off C

        Set<String> memberships = dao.resolveTransitiveMemberships("user1");
        assertEquals(Set.of("A", "B", "C", "D", "E"), memberships);
    }

    @Test
    void testBulkRestructureWithBatchOps() {
        // Set up initial structure
        List<MembershipEdge> initial = List.of(
            new MembershipEdge("dept1", "team1", MemberType.GROUP),
            new MembershipEdge("dept1", "team2", MemberType.GROUP),
            new MembershipEdge("dept2", "team3", MemberType.GROUP),
            new MembershipEdge("team1", "user1", MemberType.USER),
            new MembershipEdge("team1", "user2", MemberType.USER),
            new MembershipEdge("team2", "user3", MemberType.USER),
            new MembershipEdge("team3", "user4", MemberType.USER),
            new MembershipEdge("org", "dept1", MemberType.GROUP),
            new MembershipEdge("org", "dept2", MemberType.GROUP)
        );
        dao.addMemberships(initial);

        // Verify initial state
        Set<String> orgUsers = dao.resolveAllUsersInGroup("org");
        assertEquals(Set.of("user1", "user2", "user3", "user4"), orgUsers);

        // Restructure: flatten dept1 by moving its teams directly under org
        dao.removeMembership("dept1", "team1");
        dao.removeMembership("dept1", "team2");
        dao.addMembership("org", "team1", MemberType.GROUP);
        dao.addMembership("org", "team2", MemberType.GROUP);

        // All users should still be reachable from org
        Set<String> afterRestructure = dao.resolveAllUsersInGroup("org");
        assertEquals(Set.of("user1", "user2", "user3", "user4"), afterRestructure);

        // But user1 should no longer be transitively in dept1
        Set<String> user1Groups = dao.resolveTransitiveMemberships("user1");
        assertFalse(user1Groups.contains("dept1"));
        assertTrue(user1Groups.contains("org"));
    }
}
