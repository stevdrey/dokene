// ABOUTME: Test only wrapper around the application DataSource that records the SQL each thread prepares or executes
// ABOUTME: (spec 0025 AC-8, AC-13). It sits outside the tenant proxy, so that proxy's own set_config calls are not seen.
package io.github.stevdrey.dokene.tenant.security;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

public final class RecordedStatements {
    private record Recorded(long thread, String sql) {
    }

    private final List<Recorded> statements = new CopyOnWriteArrayList<>();

    /** Forgets everything recorded so far, on every thread. */
    public void clear() {
        statements.clear();
    }

    /** The SQL the calling thread prepared or executed since the last {@link #clear()}, in order. */
    public List<String> onThisThread() {
        long thread = Thread.currentThread().threadId();
        return statements.stream().filter(recorded -> recorded.thread() == thread).map(Recorded::sql).toList();
    }

    private void record(String sql) {
        statements.add(new Recorded(Thread.currentThread().threadId(), sql));
    }

    private DataSource wrap(DataSource target) {
        return new DelegatingDataSource(target) {
            @Override
            public Connection getConnection() throws SQLException {
                return recording(Connection.class, super.getConnection());
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return recording(Connection.class, super.getConnection(username, password));
            }
        };
    }

    /** Records every call whose first argument is SQL text, and wraps the plain statements a connection creates. */
    private <T> T recording(Class<T> type, T target) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, arguments) -> {
                    if (arguments != null && arguments.length > 0 && arguments[0] instanceof String sql
                            && (method.getName().startsWith("prepare") || method.getName().startsWith("execute")
                                    || method.getName().equals("addBatch"))) {
                        record(sql);
                    }
                    try {
                        Object result = method.invoke(target, arguments);
                        return method.getName().equals("createStatement") && result instanceof Statement statement
                                ? recording(Statement.class, statement) : result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                }));
    }

    /** Import into a Spring Boot test to record what the application DataSource is asked to run. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Configuration {
        /** One recorder for every test context: a post processor must not depend on another bean. */
        private static final RecordedStatements RECORDED = new RecordedStatements();

        @Bean
        RecordedStatements recordedStatements() {
            return RECORDED;
        }

        @Bean
        static BeanPostProcessor statementRecordingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    return beanName.equals("dataSource") && bean instanceof DataSource dataSource
                            ? RECORDED.wrap(dataSource) : bean;
                }
            };
        }
    }
}
