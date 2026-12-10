package vn.edu.sales.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.infrastructure.persistence.DataSourceTelemetryRecorder;

import javax.sql.DataSource;

@Configuration
public class TelemetryConfig {

    @Bean
    public DataSourceTelemetryRecorder dataSourceTelemetryRecorder() {
        return new DataSourceTelemetryRecorder();
    }

    @Bean
    public static BeanPostProcessor dataSourceTelemetryPostProcessor(
            ObjectProvider<DataSourceTelemetryRecorder> recorderProvider
    ) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof DataSource dataSource && "dataSource".equals(beanName)) {
                    DataSourceTelemetryRecorder recorder = recorderProvider.getIfAvailable();
                    return recorder != null ? recorder.wrap(dataSource) : dataSource;
                }
                return bean;
            }
        };
    }
}
