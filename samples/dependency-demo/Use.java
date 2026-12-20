import fixture.Library;

// Source-only fixture. Prepare fixture-library.jar using scripts/prepare-demo.ps1.
class Use {
    String run() {
        return Library.hello();
    }
}
