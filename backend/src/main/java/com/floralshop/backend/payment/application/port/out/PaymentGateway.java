package com.floralshop.backend.payment.application.port.out;

// Puerto de salida hacia una pasarela de pago (ADR 0003 y 0014). Cada pasarela es un adaptador en infra.
// Crece solo cuando hace falta: consultar y cancelar llegan en la parte 2 del PR 2 (ADR 0016, F, "El adaptador de la
// pasarela").
public interface PaymentGateway {

    // Identificador de la pasarela, el mismo que se guarda en la política y en cada pago ("mercadopago").
    String provider();

    // Si el servidor tiene sus credenciales. Sin ellas, sus combinaciones no se ofrecen (ADR 0014, punto 2).
    boolean isConfigured();

    // Crea el cobro en la pasarela. Si la pasarela falla, lanza PaymentGatewayException.
    CheckoutSession createCheckout(CheckoutRequest request);

    // Consulta el estado real del cobro y lo traduce (ADR 0016, D.2 y D.4, pasos 3 y 4).
    // Si la pasarela no responde, o responde algo anómalo (un 4xx, un 200 que no es JSON u otro id), lanza
    // PaymentGatewayException: no se cambia nada y quien llama lo trata como "no respondió" (F, punto 2).
    GatewayStatus queryStatus(String providerReference);

    // Pide cancelar un cobro que sigue abierto (ADR 0016, A.13, A.21 y P13).
    // Nunca lanza por culpa de la pasarela: el resultado lo dice, y solo CANCELLED confirma. El resultado no cambia
    // el estado de ningún pago: eso solo lo hace la consulta (D.2).
    CancelResult cancelCheckout(CancelRequest request);
}
