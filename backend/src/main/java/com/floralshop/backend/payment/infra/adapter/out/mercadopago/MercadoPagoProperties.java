package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Configuración de Mercado Pago (payment.mercadopago.* en application.yaml).
// accessToken: credencial del servidor (variable MERCADOPAGO_ACCESS_TOKEN, ADR 0006). Vacía = no se ofrece.
// webhookSecret: la clave con la que se comprueba la firma de los avisos (variable MERCADOPAGO_WEBHOOK_SECRET; ADR 0016,
//   D.4, paso 1). Se guarda sin los espacios de los extremos: el .env se lee como un archivo de propiedades, y ahí un
//   espacio al final quedaría dentro de la clave y haría fallar todas las firmas. Las claves de Mercado Pago son letras
//   y números, así que no se pierde nada. Con el token: las dos o ninguna (lo revisa MercadoPagoGateway al arrancar).
// baseUrl: la API de Mercado Pago (en las pruebas apunta a WireMock).
// returnUrl: adonde vuelve el cliente después de pagar (la página de resultado del frontend).
// checkoutExpiration: cuánto vive el cobro en Mercado Pago; 15 minutos según el ADR 0013 (punto 5).
// Los tiempos máximos con la pasarela van aquí, y no fijos en el código (ADR 0016, D.4; 2026-11-22):
//   creationConnectTimeout y creationReadTimeout: al crear el cobro (5 s y 15 s). Ahí espera el cliente.
//   statusConnectTimeout y statusReadTimeout: al consultar y al cancelar (3 s y 8 s), para que el aviso
//   responda dentro de los 22 segundos de Mercado Pago (D.4).
// Si falta uno, o no es mayor que cero, la aplicación no arranca.
@ConfigurationProperties("payment.mercadopago")
public record MercadoPagoProperties(String accessToken, String webhookSecret, String baseUrl, String returnUrl,
                                    Duration checkoutExpiration,
                                    Duration creationConnectTimeout, Duration creationReadTimeout,
                                    Duration statusConnectTimeout, Duration statusReadTimeout) {

    // El nombre de la pasarela: el que se guarda en la política y en cada pago, y el de la ruta de sus avisos.
    public static final String PROVIDER = "mercadopago";

    public MercadoPagoProperties {
        webhookSecret = webhookSecret == null ? null : webhookSecret.strip();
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

    public boolean hasWebhookSecret() {
        return webhookSecret != null && !webhookSecret.isEmpty();
    }

    // Lo más que puede tardar crear el cobro: conectar más esperar la respuesta. El plazo de gracia de un intento
    // a medio crear tiene que ser mayor que esto (ADR 0016, D.3); lo revisa PaymentBeanConfig al arrancar.
    public Duration longestCreationWait() {
        return creationConnectTimeout.plus(creationReadTimeout);
    }

    // Un record escribe todos sus valores en toString, y el token y la clave son secretos: si algo llegara a escribir
    // esta configuración en el log, solo se vería si están o no.
    @Override
    public String toString() {
        return "MercadoPagoProperties[accessToken=" + (hasAccessToken() ? "(presente)" : "(vacío)")
                + ", webhookSecret=" + (hasWebhookSecret() ? "(presente)" : "(vacía)")
                + ", baseUrl=" + baseUrl + ", returnUrl=" + returnUrl
                + ", checkoutExpiration=" + checkoutExpiration
                + ", creationConnectTimeout=" + creationConnectTimeout
                + ", creationReadTimeout=" + creationReadTimeout
                + ", statusConnectTimeout=" + statusConnectTimeout
                + ", statusReadTimeout=" + statusReadTimeout + "]";
    }
}
