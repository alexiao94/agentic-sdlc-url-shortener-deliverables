package com.acme.shortener.domain;

/** Role of an API key: clients manage their own links, operators also administer keys and metrics. */
public enum Role {
    CLIENT,
    OPERATOR
}
