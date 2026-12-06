package org.springframework.dakfixture;

import liquibase.integration.spring.SpringLiquibase;

/**
 * Stands in for Boot's {@code DataSourceClosingSpringLiquibase}: a migration bean whose own class lives under
 * {@code org.springframework}, which the side-effect check skips but the migration check must not.
 */
public class ClosingSpringLiquibase extends SpringLiquibase {
}
