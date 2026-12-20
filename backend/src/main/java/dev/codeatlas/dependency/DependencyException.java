package dev.codeatlas.dependency;

public class DependencyException extends IllegalArgumentException {
    private final String code;
    private final String dependency;

    public DependencyException(String code, String dependency, String detail) {
        super(code + ": " + dependency + " — " + detail);
        this.code = code;
        this.dependency = dependency;
    }
    public String code() { return code; }
    public String dependency() { return dependency; }
}
