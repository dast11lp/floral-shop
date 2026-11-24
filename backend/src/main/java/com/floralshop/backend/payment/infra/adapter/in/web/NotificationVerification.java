package com.floralshop.backend.payment.infra.adapter.in.web;

import java.util.Objects;

import com.floralshop.backend.payment.application.port.out.NotificationRejection;

// El resultado de comprobar un aviso (ADR 0016, D.4, paso 1; decisiones 2 a 4 del paso 4, 2026-11-24).
public sealed interface NotificationVerification {

    // La firma pasó y el aviso dice de qué cobro es. La referencia va tal cual llegó, sin pasarla a minúsculas: así
    // se guardó al crear el cobro, y en minúsculas el pago no se encontraría y se perdería en silencio como
    // "referencia desconocida" (decisión 2).
    record Accepted(String providerReference) implements NotificationVerification {
        public Accepted {
            Objects.requireNonNull(providerReference, "providerReference");
        }
    }

    // La firma pasó, pero el aviso no dice de qué cobro es: no hay nada que procesar (decisión 3).
    record AcceptedWithoutReference() implements NotificationVerification {
    }

    // La firma no pasó: 401, sin procesar nada. Lleva lo que va a la línea del log (decisión 4): la referencia y la
    // hora firmada tal como llegaron (o null), y si vino el identificador de la petición.
    record Rejected(NotificationRejection reason, String providerReference, String timestamp,
                    boolean requestIdPresent) implements NotificationVerification {
        public Rejected {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
