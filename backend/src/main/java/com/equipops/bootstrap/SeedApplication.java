package com.equipops.bootstrap;

import java.util.Map;

import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.equipops.shared.security.PasswordPolicy;

/**
 * CLI entry point for the idempotent base seed script.
 */
public final class SeedApplication {

    private SeedApplication() {
    }

    public static void main(String[] args) {
        Map<String, String> env = System.getenv();
        String host = env.getOrDefault("MYSQL_HOST", "localhost");
        String port = env.getOrDefault("MYSQL_PORT", "3306");
        String database = env.getOrDefault("MYSQL_DATABASE", "equipops");
        String user = env.getOrDefault("MYSQL_USER", "equipops");
        String password = env.getOrDefault("MYSQL_PASSWORD", "");
        String demoPassword = env.get("DEMO_PASSWORD");

        if (demoPassword == null || demoPassword.isBlank()) {
            System.err.println("DEMO_PASSWORD is required for the base seed.");
            System.exit(2);
            return;
        }
        if (!PasswordPolicy.isValid(demoPassword)) {
            System.err.println("DEMO_PASSWORD must be at least 8 characters and contain both a letter and a digit.");
            System.exit(2);
            return;
        }

        String url = "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true";
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, user, password);
        try {
            DatabaseSeeder.seed(dataSource, demoPassword);
            System.out.println("Base seed completed (idempotent).");
        } catch (Exception exception) {
            System.err.println("Base seed failed: " + exception.getMessage());
            exception.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
