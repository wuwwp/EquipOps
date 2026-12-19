package com.equipops;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class EquipOpsApplication {

    public static void main(String[] args) {
        SpringApplication.run(EquipOpsApplication.class, args);
    }
}
