package demo;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

// Analysis fixture, deliberately includes a missing dependency and an ambiguous call.
interface Worker { void work(); }
@Primary @Service("first")
class FirstWorker implements Worker { public void work() {} }
@Service("second")
class SecondWorker implements Worker { public void work() {} }

class Base { void inherited() {} }

@RestController
class ResolutionCases extends Base {
    private final Worker worker;

    ResolutionCases(@Qualifier("second") Worker worker) { this.worker = worker; }

    @GetMapping("/demo")
    void run(String input, MissingDependency dependency) {
        worker.work();
        inherited();
        overload(1L);
        overload("name");
        input.trim();
        dependency.fetch();
        ambiguous(null);
    }

    void overload(long value) {}
    void overload(String value) {}
    void ambiguous(String value) {}
    void ambiguous(Integer value) {}
}
