package com.equipops.shared.persistence;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.apache.ibatis.type.BigDecimalTypeHandler;

/**
 * Normalizes database DECIMAL values to two fractional digits, matching the
 * existing inventory repository's scale-2 contract.
 */
public class Scale2BigDecimalTypeHandler extends BigDecimalTypeHandler {

    @Override
    public BigDecimal getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return scale2(super.getNullableResult(rs, columnName));
    }

    @Override
    public BigDecimal getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return scale2(super.getNullableResult(rs, columnIndex));
    }

    @Override
    public BigDecimal getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return scale2(super.getNullableResult(cs, columnIndex));
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY);
    }
}