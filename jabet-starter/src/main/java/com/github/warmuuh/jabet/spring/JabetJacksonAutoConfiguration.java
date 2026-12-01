package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.spi.JabetCodec;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Uses {@link JacksonCodec} when {@code jabet-jackson} is on the classpath. It has its own
 * {@code JsonMapper}, independent of the application's, so that changing the HTTP JSON settings
 * does not change how stored runs are read.
 */
@AutoConfiguration(before = JabetAutoConfiguration.class)
@ConditionalOnClass(JacksonCodec.class)
public class JabetJacksonAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean(JabetCodec.class)
  JacksonCodec jabetCodec() {
    return new JacksonCodec();
  }
}
