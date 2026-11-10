package run.endive.compiler.internal;

/** A valid classfile method that exceeds the splitter's configured acceptance budget. */
final class SplitMethodTooLargeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String owner;
    private final String method;

    String getClassName() {
        return owner;
    }

    String getMethodName() {
        return method;
    }

    SplitMethodTooLargeException(String owner, String method, int size) {
        super(
                "Split method "
                        + owner
                        + "."
                        + method
                        + " has "
                        + size
                        + " bytes; budget is "
                        + Math.min(Compiler.HUGE_METHOD_LIMIT, 48000));
        this.owner = owner;
        this.method = method;
    }
}
