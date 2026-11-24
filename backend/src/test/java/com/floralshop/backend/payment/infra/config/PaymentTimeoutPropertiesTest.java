package com.floralshop.backend.payment.infra.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.floralshop.backend.payment.infra.adapter.out.mercadopago.MercadoPagoProperties;

// Lo que revisa la configuración de tiempos al arrancar (ADR 0016, D.3 y D.4): con un valor que no sirve, la
// aplicación no arranca. Que application.yaml tenga los valores acordados lo prueba
// PaymentTimeoutSettingsIntegrationTest.
class PaymentTimeoutPropertiesTest {

    private static MercadoPagoProperties mercadoPago(Duration creationConnect, Duration creationRead,
                                                     Duration statusConnect, Duration statusRead) {
        return new MercadoPagoProperties("APP_USR-123", "clave-inventada", "https://api.mercadopago.com",
                "http://localhost:3000/pago/resultado", Duration.ofMinutes(15), creationConnect, creationRead,
                statusConnect, statusRead);
    }

    private static MercadoPagoProperties mercadoPagoCreating(Duration connect, Duration read) {
        return mercadoPago(connect, read, Duration.ofSeconds(3), Duration.ofSeconds(8));
    }

    // ---- Los tiempos de Mercado Pago ----

    @Test
    void theLongestCreationWaitIsConnectingPlusWaitingForTheAnswer() {
        assertThat(mercadoPagoCreating(Duration.ofSeconds(5), Duration.ofSeconds(15)).longestCreationWait())
                .isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void everyGatewayTimeoutIsRequired() {
        Duration ok = Duration.ofSeconds(3);
        assertThatThrownBy(() -> mercadoPago(null, ok, ok, ok)).hasMessageContaining("creation-connect-timeout");
        assertThatThrownBy(() -> mercadoPago(ok, null, ok, ok)).hasMessageContaining("creation-read-timeout");
        assertThatThrownBy(() -> mercadoPago(ok, ok, null, ok)).hasMessageContaining("status-connect-timeout");
        assertThatThrownBy(() -> mercadoPago(ok, ok, ok, null)).hasMessageContaining("status-read-timeout");
    }

    @Test
    void aGatewayTimeoutOfZeroOrLessIsRejected() {
        Duration ok = Duration.ofSeconds(3);
        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatThrownBy(() -> mercadoPago(invalid, ok, ok, ok))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("creation-connect-timeout");
            assertThatThrownBy(() -> mercadoPago(ok, invalid, ok, ok))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("creation-read-timeout");
            assertThatThrownBy(() -> mercadoPago(ok, ok, invalid, ok))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status-connect-timeout");
            assertThatThrownBy(() -> mercadoPago(ok, ok, ok, invalid))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status-read-timeout");
        }
    }

    // ---- La gracia de un intento a medio crear (D.3) ----

    @Test
    void theGraceMustBeLongerThanTheLongestCreationWait() {
        PaymentAttemptProperties grace = new PaymentAttemptProperties(Duration.ofMinutes(1));

        grace.requireLongerThan(Duration.ofSeconds(20));
        assertThatThrownBy(() -> grace.requireLongerThan(Duration.ofMinutes(1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("creation-grace");
        assertThatThrownBy(() -> grace.requireLongerThan(Duration.ofSeconds(65)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("creation-grace");
    }

    @Test
    void theGraceIsRequired() {
        assertThatThrownBy(() -> new PaymentAttemptProperties(null)).hasMessageContaining("creation-grace");
    }

    // El riesgo que motivó el cambio (revisión del 2026-11-22): antes, la revisión comparaba con 20 s copiados a mano.
    // Si alguien sube la espera de crear a 60 s, la aplicación ya no arranca con la gracia de 1 minuto.
    @Test
    void theBeanChecksTheGraceAgainstTheRealCreationTimeouts() {
        PaymentBeanConfig config = new PaymentBeanConfig();
        PaymentAttemptProperties grace = new PaymentAttemptProperties(Duration.ofMinutes(1));
        Clock clock = Clock.systemUTC();

        assertThat(config.paymentAttemptService(null, null, null, null, clock, grace,
                mercadoPagoCreating(Duration.ofSeconds(5), Duration.ofSeconds(15)))).isNotNull();
        assertThatThrownBy(() -> config.paymentAttemptService(null, null, null, null, clock, grace,
                mercadoPagoCreating(Duration.ofSeconds(5), Duration.ofSeconds(60))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("creation-grace");
    }

    // ---- La espera máxima de los bloqueos (D.4) ----

    @Test
    void theLockTimeoutAcceptsFromOneMillisecond() {
        assertThat(new PaymentResolutionProperties(Duration.ofSeconds(5)).lockTimeout())
                .isEqualTo(Duration.ofSeconds(5));
        assertThat(new PaymentResolutionProperties(Duration.ofMillis(1)).lockTimeout())
                .isEqualTo(Duration.ofMillis(1));
        assertThat(new PaymentResolutionProperties(Duration.ofMillis(Integer.MAX_VALUE)).lockTimeout())
                .isEqualTo(Duration.ofMillis(Integer.MAX_VALUE));
    }

    // Justo por encima del entero más grande de milisegundos, y un valor tan grande que pasarlo a milisegundos
    // desbordaría la cuenta: los dos se rechazan con el mismo mensaje, sin otra excepción.
    @Test
    void aLockTimeoutBeyondTheLargestIntegerIsRejected() {
        for (Duration tooLong : new Duration[] {Duration.ofMillis(Integer.MAX_VALUE + 1L),
                Duration.ofSeconds(Long.MAX_VALUE)}) {
            assertThatThrownBy(() -> new PaymentResolutionProperties(tooLong))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lock-timeout");
        }
    }

    // 0 es NOWAIT en JPA: un valor menor que 1 ms se redondearía a 0. Tampoco uno negativo, ni uno que no quepa en
    // un entero de milisegundos.
    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT0.0005S", "-PT1S", "PT600H"})
    void anInvalidLockTimeoutIsRejected(String value) {
        assertThatThrownBy(() -> new PaymentResolutionProperties(Duration.parse(value)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lock-timeout");
    }

    @Test
    void theLockTimeoutIsRequired() {
        assertThatThrownBy(() -> new PaymentResolutionProperties(null)).hasMessageContaining("lock-timeout");
    }
}
