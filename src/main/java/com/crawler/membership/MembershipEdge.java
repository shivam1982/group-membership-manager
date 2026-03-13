package com.crawler.membership;

/**
 * Represents a single group-to-member edge.
 */
public record MembershipEdge(String groupName, String member, MemberType memberType) {
}
