package com.plass.support;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Simulates a connection that drops after PostgreSQL committed but before the client got the answer:
 * while armed, the next {@code commit()} really commits and then throws. Only test classes that import
 * {@link Config} get the wrapped DataSource; the switch fires once and disarms itself, so nothing else
 * on any thread is affected.
 */
public final class LostCommitAck {

    private static final AtomicBoolean ARMED = new AtomicBoolean();

    private LostCommitAck() {
    }

    /** The next commit on any connection commits for real, then fails with "connection reset". */
    public static void arm() {
        ARMED.set(true);
    }

    public static void disarm() {
        ARMED.set(false);
    }

    public static boolean isArmed() {
        return ARMED.get();
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean
        static BeanPostProcessor lostCommitAckDataSourcePostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof DataSource dataSource && !Proxy.isProxyClass(bean.getClass())) {
                        return wrap(dataSource);
                    }
                    return bean;
                }
            };
        }
    }

    private static DataSource wrap(DataSource target) {
        return (DataSource) Proxy.newProxyInstance(LostCommitAck.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Object result = invoke(target, method, args);
                    return "getConnection".equals(method.getName()) ? wrap((Connection) result) : result;
                });
    }

    private static Connection wrap(Connection target) {
        return (Connection) Proxy.newProxyInstance(LostCommitAck.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    Object result = invoke(target, method, args);
                    if ("commit".equals(method.getName()) && ARMED.compareAndSet(true, false)) {
                        throw new SQLException("connection reset");
                    }
                    return result;
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        }
        catch (InvocationTargetException ex) {
            throw ex.getTargetException();
        }
    }
}
