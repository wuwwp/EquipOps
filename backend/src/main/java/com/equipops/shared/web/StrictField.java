package com.equipops.shared.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Field metadata for {@link StrictJson} request DTO binding.
 * required fields must be present and non-null; nullable fields additionally
 * accept an explicit JSON null, matching the OpenAPI contract.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
public @interface StrictField {

    boolean required() default false;

    boolean nullable() default false;
}
