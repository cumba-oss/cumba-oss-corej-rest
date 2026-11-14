package net.cumba.corej.rest.config;

import java.util.List;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * The split deployment's CORS policy ({@code PLAN-feature-rest-report-surface} RS4): the web SPA at
 * an origin of its own ({@code corej-web}'s {@code API_BASE_URL}) calls {@code /api/**} directly,
 * and the origins in {@code corej.cors.allowed-origins} may.
 *
 * <ul>
 * <li><b>Empty list ⇒ no CORS handling is registered at all</b> — today's behaviour, every
 * same-origin shape (CL-O13-P5b M2). Neither obvious shape keeps that: a configuration with an
 * empty origin list refuses every request whose {@code Origin} is not this service's own
 * scheme://host (behind a proxy that rewrites {@code Host}, every browser POST / PATCH / DELETE),
 * and a mapping without origins applies Spring's permit-all defaults.</li>
 * <li>A <b>servlet {@link CorsFilter}</b>, not a WebMvc {@code CorsRegistry} (CL-O13-P5b M5): the
 * filter writes its headers before the dispatcher runs, so a failure raised before the handler
 * mapping (a multipart upload over the size cap) or answered by an exception handler (a 404
 * {@code ProblemDetail}) still carries {@code Access-Control-Allow-Origin}, and the SPA reads the
 * problem instead of a network error.</li>
 * <li>Exact origins, never {@code *}; <b>no credentials</b> (this service has no cookie and no
 * session); the methods of {@link #ALLOWED_METHODS} — a guard test keeps them a superset of every
 * {@code /api/**} mapping's; headers {@code Content-Type} and {@code Accept}; no exposed header
 * (the SPA reads none).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class CorsConfig
{

    /** The methods a cross-origin caller may use: those of every {@code /api/**} mapping. */
    static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PATCH", "DELETE");

    /** The request headers a cross-origin caller may send. */
    static final List<String> ALLOWED_HEADERS = List.of("Content-Type", "Accept");

    /**
     * The CORS filter over {@code /api/**}, registered only when {@code corej.cors.allowed-origins}
     * names an origin.
     *
     * @param aProperties
     *            the service configuration
     * @return the registration; disabled (no filter at all) for an empty list
     * @throws IllegalStateException
     *             at start-up for a blank origin or {@code *}: the list names exact origins
     */
    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilter(CorejProperties aProperties)
    {
        List<String> origins = aProperties.getCors().getAllowedOrigins();
        for (String origin : origins)
        {
            if (origin.isBlank() || origin.contains("*"))
            {
                throw new IllegalStateException("corej.cors.allowed-origins lists '" + origin
                        + "': give exact origins, https://host[:port], never a pattern or *");
            }
        }
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(origins);
        cors.setAllowedMethods(ALLOWED_METHODS);
        cors.setAllowedHeaders(ALLOWED_HEADERS);
        cors.setAllowCredentials(false);
        cors.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", cors);
        FilterRegistrationBean<CorsFilter> registration = new FilterRegistrationBean<>(
                new CorsFilter(source));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.setEnabled(!origins.isEmpty());
        return registration;
    }
}
