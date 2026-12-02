package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

// El token y la clave de los avisos de Mercado Pago al arrancar (ADR 0016, D.4, paso 1; decisión 7 del paso 4,
// 2026-11-24): las dos o ninguna, y nunca un valor secreto en un mensaje.
// Se arranca solo lo de Mercado Pago (su configuración y su adaptador), con Spring de verdad: así se ve el error de
// arranque completo, con todas sus causas, que es lo que quedaría en el log. Valores inventados.
class MercadoPagoCredentialsTest {

    private static final String TOKEN = "APP_USR-token-inventado-que-no-debe-verse";
    private static final String SECRET = "clave-inventada-que-no-debe-verse";

    @Configuration
    @EnableConfigurationProperties(MercadoPagoProperties.class)
    @Import(MercadoPagoGateway.class)
    static class OnlyMercadoPago {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(OnlyMercadoPago.class)
            .withPropertyValues(
                    "payment.mercadopago.base-url=https://api.mercadopago.com",
                    "payment.mercadopago.return-url=http://localhost:3000/pago/resultado",
                    "payment.mercadopago.checkout-expiration=PT15M",
                    "payment.mercadopago.creation-connect-timeout=5s",
                    "payment.mercadopago.creation-read-timeout=15s",
                    "payment.mercadopago.status-connect-timeout=3s",
                    "payment.mercadopago.status-read-timeout=8s");

    private static String fullText(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    @Test
    void withTheTokenAndWithoutTheSecretItDoesNotStartAndDoesNotShowTheToken() {
        runner.withPropertyValues("payment.mercadopago.access-token=" + TOKEN).run(context -> {
            assertThat(context).hasFailed();
            assertThat(fullText(context.getStartupFailure()))
                    .contains("MERCADOPAGO_WEBHOOK_SECRET")
                    .doesNotContain(TOKEN);
        });
    }

    @Test
    void withTheSecretAndWithoutTheTokenItDoesNotStartAndDoesNotShowTheSecret() {
        runner.withPropertyValues("payment.mercadopago.webhook-secret=" + SECRET).run(context -> {
            assertThat(context).hasFailed();
            assertThat(fullText(context.getStartupFailure()))
                    .contains("MERCADOPAGO_ACCESS_TOKEN")
                    .doesNotContain(SECRET);
        });
    }

    @Test
    void withBothOrNoneItStarts() {
        runner.withPropertyValues("payment.mercadopago.access-token=" + TOKEN,
                "payment.mercadopago.webhook-secret=" + SECRET).run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(MercadoPagoGateway.class).isConfigured()).isTrue();
                });
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(MercadoPagoGateway.class).isConfigured()).isFalse();
        });
    }

    // application.yaml lee las dos de sus variables de entorno, y sin valor por defecto: si el nombre de una variable
    // estuviera mal escrito, en producción la clave quedaría vacía sin que nadie lo note hasta el despliegue.
    @Test
    void applicationYamlReadsBothFromTheirEnvironmentVariables() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application.yaml", new ClassPathResource("application.yaml"));

        assertThat(sources).isNotEmpty();
        assertThat(sources.get(0).getProperty("payment.mercadopago.access-token"))
                .hasToString("${MERCADOPAGO_ACCESS_TOKEN:}");
        assertThat(sources.get(0).getProperty("payment.mercadopago.webhook-secret"))
                .hasToString("${MERCADOPAGO_WEBHOOK_SECRET:}");
    }

    // Un espacio al final del .env (que se lee como archivo de propiedades) quedaría dentro de la clave.
    @Test
    void theSecretIsKeptWithoutSurroundingSpaces() {
        assertThat(properties(TOKEN, "  " + SECRET + " \t").webhookSecret()).isEqualTo(SECRET);
        assertThat(properties(TOKEN, "   ").hasWebhookSecret()).isFalse();
        assertThat(properties(TOKEN, null).hasWebhookSecret()).isFalse();
    }

    // Si algo escribiera la configuración en el log, solo se vería si el token y la clave están.
    @Test
    void theConfigurationNeverShowsTheTokenOrTheSecret() {
        assertThat(properties(TOKEN, SECRET).toString())
                .doesNotContain(TOKEN, SECRET)
                .contains("accessToken=(presente)", "webhookSecret=(presente)", "https://api.mercadopago.com");
        assertThat(properties(null, null).toString()).contains("accessToken=(vacío)", "webhookSecret=(vacía)");
    }

    private static MercadoPagoProperties properties(String token, String secret) {
        return new MercadoPagoProperties(token, secret, "https://api.mercadopago.com",
                "http://localhost:3000/pago/resultado", Duration.ofMinutes(15), Duration.ofSeconds(5),
                Duration.ofSeconds(15), Duration.ofSeconds(3), Duration.ofSeconds(8));
    }
}
