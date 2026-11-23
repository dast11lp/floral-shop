package com.floralshop.backend.payment.infra.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.payment.infra.adapter.out.mercadopago.MercadoPagoProperties;
import com.zaxxer.hikari.HikariDataSource;

// Los tiempos acordados en el ADR 0016 (D.3 y D.4), tal como los carga la aplicación desde application.yaml.
// Si alguien cambia uno, esta prueba lo hace visible: el cambio tiene que pasar también por el ADR.
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PaymentTimeoutSettingsIntegrationTest {

    @Autowired
    MercadoPagoProperties mercadoPago;

    @Autowired
    PaymentAttemptProperties attempts;

    @Autowired
    PaymentResolutionProperties resolution;

    @Autowired
    DataSource dataSource;

    @Test
    void creatingTheCheckoutWaitsFiveAndFifteenSeconds() {
        assertThat(mercadoPago.creationConnectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(mercadoPago.creationReadTimeout()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void queryingAndCancellingWaitThreeAndEightSeconds() {
        assertThat(mercadoPago.statusConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(mercadoPago.statusReadTimeout()).isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void theGraceIsOneMinuteAndTheLocksWaitFiveSeconds() {
        assertThat(attempts.creationGrace()).isEqualTo(Duration.ofMinutes(1));
        assertThat(resolution.lockTimeout()).isEqualTo(Duration.ofSeconds(5));
    }

    // Para toda la aplicación (D.4, precisión del 2026-11-20).
    @Test
    void aFreeConnectionIsAwaitedAtMostThreeSeconds() throws SQLException {
        assertThat(dataSource.unwrap(HikariDataSource.class).getConnectionTimeout()).isEqualTo(3000);
    }
}
