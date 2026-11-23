package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Configuración de Mercado Pago (payment.mercadopago.* en application.yaml).
// accessToken: credencial del servidor (variable MERCADOPAGO_ACCESS_TOKEN, ADR 0006). Vacía = no se ofrece.
// baseUrl: la API de Mercado Pago (en las pruebas apunta a WireMock).
// returnUrl: adonde vuelve el cliente después de pagar (la página de resultado del frontend).
// checkoutExpiration: cuánto vive el cobro en Mercado Pago; 15 minutos según el ADR 0013 (punto 5).
// Los tiempos máximos con la pasarela van aquí, y no fijos en el código (ADR 0016, D.4; 2026-11-22):
//   creationConnectTimeout y creationReadTimeout: al crear el cobro (5 s y 15 s). Ahí espera el cliente.
//   statusConnectTimeout y statusReadTimeout: al consultar y al cancelar (3 s y 8 s), para que el aviso
//   responda dentro de los 22 segundos de Mercado Pago (D.4).
// Si falta uno, o no es mayor que cero, la aplicación no arranca.
@ConfigurationProperties("payment.mercadopago")
public record MercadoPagoProperties(String accessToken, String baseUrl, String returnUrl,
                                    Duration checkoutExpiration,
                                    Duration creationConnectTimeout, Duration creationReadTimeout,
                                    Duration statusConnectTimeout, Duration statusReadTimeout) {

    public MercadoPagoProperties {
        requirePositive(creationConnectTimeout, "creation-connect-timeout");
        requirePositive(creationReadTimeout, "creation-read-timeout");
        requirePositive(statusConnectTimeout, "status-connect-timeout");
        requirePositive(statusReadTimeout, "status-read-timeout");
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, "Falta payment.mercadopago." + name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("payment.mercadopago." + name + " debe ser mayor que cero");
        }
    }

    boolean hasAccessToken() {
        return accessToken != null && !accessToken.isBlank();
    }

    // Lo más que puede tardar crear el cobro: conectar más esperar la respuesta. El plazo de gracia de un intento
    // a medio crear tiene que ser mayor que esto (ADR 0016, D.3); lo revisa PaymentBeanConfig al arrancar.
    public Duration longestCreationWait() {
        return creationConnectTimeout.plus(creationReadTimeout);
    }
}
