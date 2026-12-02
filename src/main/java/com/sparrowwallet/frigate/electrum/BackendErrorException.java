package com.sparrowwallet.frigate.electrum;

import com.github.arteam.simplejsonrpc.client.exception.JsonRpcException;
import com.github.arteam.simplejsonrpc.core.annotation.JsonRpcError;
import com.github.arteam.simplejsonrpc.core.domain.ErrorMessage;

/**
 * An error returned by the backend Electrum server, relayed to the client with its code and message. The JSON-RPC server takes an error's code
 * from the annotation on its exception class, so there is a subclass for each code Electrum servers use, and any other code is reported as an
 * internal error that still carries the backend's message. Extends JsonRpcException, so callers checking the backend's error code still can.
 */
public abstract class BackendErrorException extends JsonRpcException {
    //ElectrumX and Fulcrum use these for a request they refuse and for an error from their node
    private static final int BAD_REQUEST = 1;
    private static final int DAEMON_ERROR = 2;

    private BackendErrorException(ErrorMessage errorMessage) {
        super(errorMessage);
    }

    /**
     * @return the backend's message, with its data if any
     */
    @Override
    public String getMessage() {
        ErrorMessage errorMessage = getErrorMessage();
        return errorMessage.getMessage() + (errorMessage.getData() == null ? "" : " (" + errorMessage.getData() + ")");
    }

    public static BackendErrorException of(JsonRpcException e) {
        ErrorMessage errorMessage = e.getErrorMessage();
        return switch(errorMessage.getCode()) {
            case BAD_REQUEST -> new BadRequest(errorMessage);
            case DAEMON_ERROR -> new DaemonError(errorMessage);
            case -32600 -> new InvalidRequest(errorMessage);
            case -32601 -> new MethodNotFound(errorMessage);
            case -32602 -> new InvalidParams(errorMessage);
            default -> new Other(errorMessage);
        };
    }

    @JsonRpcError(code = BAD_REQUEST)
    private static final class BadRequest extends BackendErrorException {
        private BadRequest(ErrorMessage errorMessage) {
            super(errorMessage);
        }
    }

    @JsonRpcError(code = DAEMON_ERROR)
    private static final class DaemonError extends BackendErrorException {
        private DaemonError(ErrorMessage errorMessage) {
            super(errorMessage);
        }
    }

    @JsonRpcError(code = -32600)
    private static final class InvalidRequest extends BackendErrorException {
        private InvalidRequest(ErrorMessage errorMessage) {
            super(errorMessage);
        }
    }

    @JsonRpcError(code = -32601)
    private static final class MethodNotFound extends BackendErrorException {
        private MethodNotFound(ErrorMessage errorMessage) {
            super(errorMessage);
        }
    }

    @JsonRpcError(code = -32602)
    private static final class InvalidParams extends BackendErrorException {
        private InvalidParams(ErrorMessage errorMessage) {
            super(errorMessage);
        }
    }

    @JsonRpcError(code = -32603)
    private static final class Other extends BackendErrorException {
        private Other(ErrorMessage errorMessage) {
            super(errorMessage);
        }
    }
}
