package com.floralshop.backend.payment.infra.config;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Configuración de cómo se resuelve un pago con lo que informa la pasarela (payment.resolution.* en application.yaml):
// el aviso de Mercado Pago y, más adelante, la conciliación (ADR 0016, D.4 y A.17).
// lockTimeout: cuánto se espera, como máximo, el bloqueo del pedido y el del pago (5 s, D.4). Cada bloqueo tiene
// su propio límite; con dos esperas de conexión y dos de bloqueo, el peor caso pasa de los 22 s, y eso está
// aceptado (D.4, revisión del 2026-11-22).
// En JPA, 0 significa "no esperar nada" (NOWAIT). Por eso un valor menor que 1 ms, que se redondearía a 0, no
// arranca la aplicación; tampoco uno que no quepa en un entero de milisegundos.
@ConfigurationProperties("payment.resolution")
record PaymentResolutionProperties(Duration lockTimeout) {

    private static final Duration MIN = Duration.ofMillis(1);
    private static final Duration MAX = Duration.ofMillis(Integer.MAX_VALUE);

    PaymentResolutionProperties {
        Objects.requireNonNull(lockTimeout, "Falta payment.resolution.lock-timeout");
        // Se compara como Duration, sin pasar a milisegundos: un valor enorme no desborda la cuenta.
        if (lockTimeout.compareTo(MIN) < 0 || lockTimeout.compareTo(MAX) > 0) {
            throw new IllegalArgumentException("payment.resolution.lock-timeout debe estar entre 1 ms y "
                    + Integer.MAX_VALUE + " ms; vale " + lockTimeout);
        }
    }
}
