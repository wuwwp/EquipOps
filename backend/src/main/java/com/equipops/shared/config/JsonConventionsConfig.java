package com.equipops.shared.config;

import java.math.BigDecimal;
import java.util.TimeZone;
import java.util.regex.Pattern;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.module.SimpleModule;

/**
 * Base JSON conventions: ISO-8601 UTC timestamps and decimals carried as
 * plain decimal strings (scientific notation is rejected on input).
 */
@Configuration
public class JsonConventionsConfig {

    private static final Pattern DECIMAL_PATTERN = Pattern.compile("^-?\\d+(\\.\\d+)?$");

    @Bean
    public JsonMapperBuilderCustomizer equipOpsJsonMapperBuilderCustomizer() {
        return builder -> {
            builder.defaultTimeZone(TimeZone.getTimeZone("UTC"));
            builder.configure(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS, false);
            builder.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
            builder.addModule(decimalAsStringModule());
        };
    }

    private static SimpleModule decimalAsStringModule() {
        SimpleModule module = new SimpleModule("equipops-decimal-as-string");
        module.addSerializer(BigDecimal.class, new DecimalStringSerializer());
        module.addDeserializer(BigDecimal.class, new StrictDecimalDeserializer());
        return module;
    }

    static final class DecimalStringSerializer extends ValueSerializer<BigDecimal> {

        @Override
        public void serialize(BigDecimal value, JsonGenerator generator, SerializationContext context)
                throws JacksonException {
            generator.writeString(value.toPlainString());
        }
    }

    static final class StrictDecimalDeserializer extends ValueDeserializer<BigDecimal> {

        @Override
        public BigDecimal deserialize(JsonParser parser, DeserializationContext context) throws JacksonException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(BigDecimal.class, "decimal value must be a JSON string");
            }
            String text = parser.getString();
            if (!DECIMAL_PATTERN.matcher(text).matches()) {
                return context.reportInputMismatch(BigDecimal.class,
                        "decimal value must be a plain decimal string without exponent: %s", text);
            }
            return new BigDecimal(text);
        }
    }
}
