package com.tomatolive.shared.config;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DatabaseConfiguration {

    private static final String POSTGRES_DRIVER_CLASS = "org.postgresql.Driver";
    private static final String POOL_NAME = "tomato-live-pool";

    @Bean
    DataSource dataSource(DatabaseProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(properties.url());
        dataSource.setUsername(properties.username());
        dataSource.setPassword(properties.password());
        dataSource.setDriverClassName(POSTGRES_DRIVER_CLASS);
        dataSource.setPoolName(POOL_NAME);
        return dataSource;
    }
}
