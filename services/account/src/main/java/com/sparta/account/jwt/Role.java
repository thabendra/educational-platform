package com.sparta.account.jwt;

/**
 * A user's role, as the access token's role claim carries it: the values of contracts/openapi/common.yaml's Role
 * (and of the GraphQL and proto Role enums, without the proto's unset value).
 */
public enum Role { CUSTOMER, VENDOR, SUPER_ADMIN }
