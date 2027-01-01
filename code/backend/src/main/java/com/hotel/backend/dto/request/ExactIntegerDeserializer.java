package com.hotel.backend.dto.request;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

import java.io.IOException;

/** Keep legacy integer strings, but never coerce booleans or truncate JSON floating point numbers. */
public final class ExactIntegerDeserializer extends JsonDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (parser.hasToken(JsonToken.VALUE_NUMBER_INT)) return parser.getLongValue();
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            String value = parser.getText().trim();
            if (value.isEmpty()) return null;
            if (value.matches("[+-]?[0-9]+")) {
                try {
                    return Long.valueOf(value);
                } catch (NumberFormatException ignored) {
                    // Report overflow through the same input error as an invalid number.
                }
            }
        }
        return context.reportInputMismatch(Long.class, "Giá trị phải là số nguyên trong phạm vi cho phép.");
    }

    /** Room folios historically default a missing primitive fee to zero. Other amounts remain nullable. */
    public static final class Primitive extends JsonDeserializer<Long> {
        private final ExactIntegerDeserializer integers = new ExactIntegerDeserializer();

        @Override
        public Long getNullValue(DeserializationContext context) {
            return 0L;
        }

        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            Long value = integers.deserialize(parser, context);
            return value != null ? value : getNullValue(context);
        }
    }

    public static final class Quantity extends JsonDeserializer<Integer> {
        private final ExactIntegerDeserializer integers = new ExactIntegerDeserializer();

        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            Long value = integers.deserialize(parser, context);
            if (value == null) return null;
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                return context.reportInputMismatch(Integer.class, "Số lượng vượt giới hạn cho phép.");
            }
            return value.intValue();
        }
    }
}
