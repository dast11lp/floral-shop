package com.floralshop.backend.payment.application.port.out;

import java.util.Objects;
import java.util.regex.Pattern;

// El estado de un cobro según la pasarela, ya traducido (ADR 0016, D.4 y F, "El adaptador de la pasarela", punto 1).
// outcome: qué significa para nosotros. Solo el adaptador de cada pasarela decide cuál es.
// providerStatus y providerStatusDetail: los valores originales del proveedor, para guardarlos (D.1).
//   - En los resultados conocidos cumplen el formato de abajo, que cabe en las columnas de V10. El detalle puede
//     faltar: Mercado Pago no lo envía en una order recién creada (ADR 0016, H).
//   - Con UNRECOGNIZED llegan tal cual, sin comprobar: nunca se guardan (D.4).
// approvedTransactionsAnomaly: la marca de A.22. Solo existe con APPROVED y no cambia la decisión: el pago queda
//   PAID igual, con un error operativo y una alerta.
public record GatewayStatus(Outcome outcome, String providerStatus, String providerStatusDetail,
                            boolean approvedTransactionsAnomaly) {

    // Los cinco resultados de D.4, con "cerrado" separado en sus dos variantes (EXPIRED y CANCELLED).
    // UNCHANGED y UNRECOGNIZED no son intercambiables: el segundo pide un error operativo y una alerta.
    public enum Outcome { APPROVED, EXPIRED, CANCELLED, REFUNDED, UNCHANGED, UNRECOGNIZED }

    // El largo de las columnas provider_status y provider_status_detail (migración V10).
    public static final int MAX_PROVIDER_VALUE_LENGTH = 50;

    // Minúsculas, números y guion bajo. No basta con el largo: un valor corto con un carácter nulo hace fallar
    // el guardado en PostgreSQL (ADR 0016, F, punto 1).
    private static final Pattern PROVIDER_VALUE = Pattern.compile("[a-z0-9_]{1," + MAX_PROVIDER_VALUE_LENGTH + "}");

    // Segunda garantía: el adaptador ya decide cuándo un valor es válido; aquí se vuelve a comprobar antes de que
    // un resultado conocido llegue a la base. El mensaje no incluye el valor, que puede traer cualquier cosa.
    public GatewayStatus {
        Objects.requireNonNull(outcome, "El resultado es obligatorio");
        if (outcome != Outcome.UNRECOGNIZED) {
            if (!isProviderValue(providerStatus)) {
                throw new IllegalArgumentException("El estado del proveedor falta o no cumple el formato");
            }
            if (providerStatusDetail != null && !isProviderValue(providerStatusDetail)) {
                throw new IllegalArgumentException("El detalle del proveedor no cumple el formato");
            }
        }
        if (approvedTransactionsAnomaly && outcome != Outcome.APPROVED) {
            throw new IllegalArgumentException("La marca de A.22 solo vale con un resultado APPROVED");
        }
    }

    // Un resultado conocido, sin la marca de A.22.
    public static GatewayStatus of(Outcome outcome, String providerStatus, String providerStatusDetail) {
        return new GatewayStatus(outcome, providerStatus, providerStatusDetail, false);
    }

    // Lo que llegó, tal cual, para el error operativo. No se guarda nada (D.4).
    public static GatewayStatus unrecognized(String providerStatus, String providerStatusDetail) {
        return new GatewayStatus(Outcome.UNRECOGNIZED, providerStatus, providerStatusDetail, false);
    }

    // Si un valor del proveedor cumple el formato que se puede guardar.
    public static boolean isProviderValue(String value) {
        return value != null && PROVIDER_VALUE.matcher(value).matches();
    }
}
