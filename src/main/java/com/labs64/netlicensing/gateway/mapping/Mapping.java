package com.labs64.netlicensing.gateway.mapping;

import java.util.List;
import java.util.Map;

public record Mapping(String source, Verify verify, InputFormat input, Events events, AckMode ack,
        Map<String, List<Step>> on) {
}
