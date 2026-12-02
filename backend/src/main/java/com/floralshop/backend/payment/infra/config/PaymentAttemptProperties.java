package com.floralshop.backend.payment.infra.config;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Configuración de los intentos de pago (payment.attempt.* en application.yaml).
// creationGrace: cuánto se espera a un intento sin enlace antes de darlo por "a medio crear" y cerrarlo
// (ADR 0016, D.3). Va en la configuración y no en la base porque depende de los tiempos de espera con la
// pasarela: tiene que ser mayor que lo más que puede tardar crear el cobro. Si no, se cerraría un intento cuya
// respuesta todavía puede llegar. Esa comparación se hace al arrancar con los tiempos reales de la pasarela
// (PaymentBeanConfig), sin copiarlos aquí: si alguien los cambia, la revisión los sigue.
@ConfigurationProperties("payment.attempt")
record PaymentAttemptProperties(Duration creationGrace) {

    PaymentAttemptProperties {
        Objects.requireNonNull(creationGrace, "Falta payment.attempt.creation-grace");
    }

    // Falla si la gracia no es mayor que la espera más larga con la pasarela al crear el cobro.
    void requireLongerThan(Duration longestCreationWait) {
        if (creationGrace.compareTo(longestCreationWait) <= 0) {
            throw new IllegalStateException("payment.attempt.creation-grace (" + creationGrace + ") debe ser mayor "
                    + "que la espera máxima con la pasarela al crear el cobro (" + longestCreationWait + ")");
        }
    }
}
