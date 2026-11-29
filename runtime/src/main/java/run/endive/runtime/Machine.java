package run.endive.runtime;

import run.endive.wasm.WasmEngineException;

@FunctionalInterface
public interface Machine extends AutoCloseable {

    long[] call(int funcId, long[] args) throws WasmEngineException;

    default long[] call(int funcId, long[] args, Object[] refArgs) throws WasmEngineException {
        return call(funcId, args);
    }

    /** Call function {@code funcId} with separate numeric and Object ref arguments, returning a {@link CallResult}. */
    default CallResult callWithRefs(int funcId, long[] args, Object[] refArgs)
            throws WasmEngineException {
        return CallResult.of(call(funcId, args, refArgs), null);
    }

    /**
     * Execute one trampoline step for {@code funcId}, resolving same-instance tail calls locally
     * and returning immediately with {@link Instance#isTailCallPending()} set if execution exits
     * via a cross-instance tail call.
     */
    default long[] callStep(int funcId, long[] args, Object[] refArgs) throws WasmEngineException {
        return refArgs == null ? call(funcId, args) : callWithRefs(funcId, args, refArgs).longs();
    }

    /**
     * Reference-aware counterpart to {@link #callStep(int, long[], Object[])}.
     */
    default CallResult callWithRefsStep(int funcId, long[] args, Object[] refArgs)
            throws WasmEngineException {
        return callWithRefs(funcId, args, refArgs);
    }

    @Override
    default void close() {}
}
