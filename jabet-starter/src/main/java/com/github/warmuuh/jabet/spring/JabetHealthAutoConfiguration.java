package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.runtime.JabetRuntime;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;

/**
 * Adds the {@link JabetHealthIndicator} when Spring Boot's health support is on the classpath
 * (switch off with {@code management.health.jabet.enabled=false}).
 */
@AutoConfiguration(after = JabetAutoConfiguration.class)
@ConditionalOnClass(HealthIndicator.class)
@ConditionalOnBean(JabetRuntime.class)
@ConditionalOnEnabledHealthIndicator("jabet")
public class JabetHealthAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean(name = "jabetHealthIndicator")
  JabetHealthIndicator jabetHealthIndicator(JabetRuntime runtime) {
    return new JabetHealthIndicator(runtime);
  }
}
