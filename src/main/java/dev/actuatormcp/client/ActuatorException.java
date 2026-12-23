package dev.actuatormcp.client;

/** An Actuator call failed. The message says what went wrong and, where possible, how to fix it. */
public class ActuatorException extends RuntimeException {

    public ActuatorException(String message) {
        super(message);
    }

    public ActuatorException(String message, Throwable cause) {
        super(message, cause);
    }
}
