package sonmal.agent;

/** 명세서 2.6 ErrorBody 를 예외로. code 는 9장 오류 코드. */
public class AgentException extends RuntimeException {
    private final String code;
    private final boolean retryable;

    public AgentException(String code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    public String code() { return code; }

    public boolean retryable() { return retryable; }
}
