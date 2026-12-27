package com.equipops.sla;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class SlaServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-17T00:00:00Z");

    @Test
    @SuppressWarnings("unchecked")
    void scanOnceContinuesAfterSingleWorkOrderFailure() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ObjectProvider<PlatformTransactionManager> transactionManagers = mock(ObjectProvider.class);
        when(transactionManagers.getIfAvailable()).thenReturn(transactionManager);

        when(jdbcTemplate.queryForList(anyString(), eq(Long.class))).thenReturn(List.of(11L, 12L));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(11L)))
                .thenThrow(new IllegalStateException("bad row"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(12L)))
                .thenReturn(List.of());

        SlaService service = new SlaService(
                jdbcTemplate, transactionManagers, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(service.scanOnce(NOW)).isZero();
        verify(jdbcTemplate).query(anyString(), any(RowMapper.class), eq(11L));
        verify(jdbcTemplate).query(anyString(), any(RowMapper.class), eq(12L));
        verify(transactionManager).rollback(any());
    }
}