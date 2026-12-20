package com.equipops.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import com.equipops.shared.security.PasswordPolicy;

class SeedDataTest {

    @Test
    void seedDataMatchesPhaseOneBaseCatalog() {
        assertThat(SeedData.WORKSHOPS).hasSize(3);
        assertThat(SeedData.FAULT_TYPES).hasSize(6);
        assertThat(SeedData.FAULT_TYPES).extracting(SeedData.FaultType::code)
                .containsExactlyInAnyOrder("overheat", "low_pressure", "oil_leak", "noise", "vibration", "other");
        assertThat(SeedData.FAULT_TYPES).extracting(SeedData.FaultType::defaultPriority)
                .contains("urgent", "high", "medium");

        Set<String> roles = SeedData.USERS.stream().map(SeedData.User::role).collect(Collectors.toSet());
        assertThat(roles).containsExactlyInAnyOrder("operator", "technician", "supervisor", "storekeeper");
        assertThat(SeedData.USERS).allSatisfy(user ->
                assertThat(user.username()).matches("^[a-z0-9_]{3,32}$"));
        assertThat(SeedData.USERS).filteredOn(user -> user.role().equals("operator"))
                .allSatisfy(user -> assertThat(user.workshop()).isNotBlank());

        assertThat(SeedData.EQUIPMENT).hasSizeBetween(10, 20);
        assertThat(SeedData.EQUIPMENT).anySatisfy(equipment -> {
            assertThat(equipment.assetCode()).isEqualTo("CP-01-001");
            assertThat(equipment.criticality()).isEqualTo("A");
            assertThat(equipment.workshop()).isEqualTo("workshop_1");
        });
        assertThat(SeedData.EQUIPMENT).anySatisfy(equipment -> {
            assertThat(equipment.assetCode()).isEqualTo("CP-01-002");
            assertThat(equipment.criticality()).isEqualTo("C");
            assertThat(equipment.workshop()).isEqualTo("workshop_1");
        });
        assertThat(SeedData.EQUIPMENT).allSatisfy(equipment ->
                assertThat(equipment.equipmentType()).isEqualTo("air_compressor"));

        assertThat(SeedData.SPARE_PARTS).extracting(SeedData.SparePart::partCode)
                .contains("SP-OIL-001", "SP-FILTER-001");
        assertThat(SeedData.SPARE_PARTS).allSatisfy(sparePart -> {
            assertThat(sparePart.safetyStock()).isNotNull();
            assertThat(sparePart.unitPrice()).isNotNull();
        });
        assertThat(SeedData.OPENING_STOCK).hasSize(1);
        assertThat(SeedData.OPENING_STOCK.getFirst().partCode()).isEqualTo("SP-OIL-001");
        assertThat(SeedData.OPENING_STOCK.getFirst().quantity()).isEqualByComparingTo("3.00");
        assertThat(SeedData.OPENING_STOCK.getFirst().note()).isEqualTo("期初库存");
    }

    @Test
    void passwordPolicyEnforcesMinimumRule() {
        assertThat(PasswordPolicy.isValid("DemoPass123")).isTrue();
        assertThat(PasswordPolicy.isValid("abcdefgh")).isFalse();
        assertThat(PasswordPolicy.isValid("12345678")).isFalse();
        assertThat(PasswordPolicy.isValid("Demo123")).isFalse();
        assertThat(PasswordPolicy.isValid(null)).isFalse();
    }

    @Test
    void bcryptHashesDemoPasswordAndVerifies() {
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        String hash = encoder.encode("DemoPass123");

        assertThat(hash).startsWith("$2");
        assertThat(encoder.matches("DemoPass123", hash)).isTrue();
        assertThat(encoder.matches("WrongPass123", hash)).isFalse();
    }
}
