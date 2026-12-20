package com.company.migrator.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import java.io.IOException;
import java.math.BigDecimal;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Prevents JS precision loss on 64-bit Snowflake IDs (> 2^53 - 1) for both Long and integral BigDecimal values,
 * while keeping normal counters/metrics (<= 2^53 - 1) as JSON numbers.
 */
@Configuration
public class JacksonConfig {

    private static final long JS_MAX_SAFE_INTEGER = 9007199254740991L;
    private static final BigDecimal JS_MAX_SAFE_DECIMAL = BigDecimal.valueOf(JS_MAX_SAFE_INTEGER);

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer safeLongSerializerCustomizer() {
        return builder -> {
            JsonSerializer<Long> safeLongSerializer = new JsonSerializer<Long>() {
                @Override
                public void serialize(Long value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                    if (value == null) {
                        gen.writeNull();
                    } else if (Math.abs(value) > JS_MAX_SAFE_INTEGER) {
                        gen.writeString(value.toString());
                    } else {
                        gen.writeNumber(value);
                    }
                }
            };
            JsonSerializer<BigDecimal> safeBigDecimalSerializer = new JsonSerializer<BigDecimal>() {
                @Override
                public void serialize(BigDecimal value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                    if (value == null) {
                        gen.writeNull();
                    } else if (value.stripTrailingZeros().scale() <= 0
                            && value.abs().compareTo(JS_MAX_SAFE_DECIMAL) > 0) {
                        gen.writeString(value.toPlainString());
                    } else {
                        gen.writeNumber(value);
                    }
                }
            };
            builder.serializerByType(Long.class, safeLongSerializer);
            builder.serializerByType(Long.TYPE, safeLongSerializer);
            builder.serializerByType(BigDecimal.class, safeBigDecimalSerializer);
        };
    }
}
