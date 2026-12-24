package com.labs64.netlicensing.gateway.mapping;

/** Where the events are in a request. {@code each} and {@code skip} are optional. */
public record Events(Expression each, Expression id, Expression type, Expression skip) {
}
