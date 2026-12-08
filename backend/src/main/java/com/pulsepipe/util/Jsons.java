package com.pulsepipe.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

public final class Jsons {
    /** Mapper with sorted keys so equal payloads always produce equal hashes. */
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private static final ObjectMapper PLAIN = new ObjectMapper();

    private Jsons() {
    }

    public static String canonical(JsonNode node) {
        try {
            Object asTree = CANONICAL.treeToValue(node, Object.class);
            return CANONICAL.writeValueAsString(asTree);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Payload is not serialisable", e);
        }
    }

    public static String write(JsonNode node) {
        try {
            return PLAIN.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    public static JsonNode read(String json) {
        try {
            return PLAIN.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON", e);
        }
    }

    public static ObjectNode object() {
        return PLAIN.createObjectNode();
    }

    public static JsonNode valueToTree(Object value) {
        return PLAIN.valueToTree(value);
    }
}
