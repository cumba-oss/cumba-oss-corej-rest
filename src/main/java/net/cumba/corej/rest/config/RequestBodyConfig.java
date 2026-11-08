package net.cumba.corej.rest.config;

import net.cumba.corej.rest.run.CheckRunRequestKeys;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The HTTP reader's request-body rules ({@code PLAN-corej-engine-pack-l-gaps} T2fix2): the check
 * run request refuses a top-level key it does not know ({@link CheckRunRequestKeys}); every other
 * body keeps Jackson's default.
 */
@Configuration(proxyBeanMethods = false)
public class RequestBodyConfig
{

    /**
     * Adds {@link CheckRunRequestKeys} to the application's JSON mapper, the one the HTTP message
     * converters read request bodies with.
     *
     * @return the customizer
     */
    @Bean
    public JsonMapperBuilderCustomizer checkRunRequestKeys()
    {
        return builder -> builder.addHandler(new CheckRunRequestKeys());
    }
}
