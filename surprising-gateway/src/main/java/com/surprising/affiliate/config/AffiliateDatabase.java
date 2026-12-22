package com.surprising.affiliate.config;

import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 与注册共享数据源和事务，仅为返佣查询设置独立超时。 */
@Component
public final class AffiliateDatabase {
    private final JdbcTemplate template;
    private final JdbcClient jdbc;

    public AffiliateDatabase(JdbcTemplate application, AffiliateProperties properties) {
        template = new JdbcTemplate(application.getDataSource());
        template.setExceptionTranslator((task, sql, ex) ->
                "57014".equals(ex.getSQLState())
                        ? new QueryTimeoutException(task, ex)
                        : application.getExceptionTranslator().translate(task, sql, ex));
        template.setQueryTimeout(properties.getQueryTimeoutSeconds());
        jdbc = JdbcClient.create(template);
    }

    public JdbcClient jdbc() {
        return jdbc;
    }

    public JdbcTemplate template() {
        return template;
    }
}
