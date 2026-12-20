package dev.codeatlas.api;

import dev.codeatlas.task.AnalysisTasks;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/repositories/tasks")
public class TaskController {
    private final AnalysisTasks tasks;
    public TaskController(AnalysisTasks tasks) { this.tasks = tasks; }
    @PostMapping @ResponseStatus(HttpStatus.ACCEPTED)
    public AnalysisTasks.Task submit(@RequestBody RepositoryController.AnalyzeRequest request) throws IOException {
        return tasks.submit(request.sourcePath(), request.dependencyPaths());
    }
    @GetMapping public AnalysisTasks.Page list(@RequestParam(defaultValue = "0") int offset,
        @RequestParam(defaultValue = "20") int limit) { return tasks.list(offset, limit); }
    @GetMapping("/{id}") public AnalysisTasks.Task get(@PathVariable String id) throws IOException { return tasks.get(id); }
    public record ArchiveRequest(Integer keepRecent) {}
    @PostMapping("/archive")
    public AnalysisTasks.ArchiveResult archive(@RequestBody(required = false) ArchiveRequest request) throws IOException {
        int keepRecent = request == null || request.keepRecent() == null ? 100 : request.keepRecent();
        return tasks.archive(keepRecent);
    }
    @PostMapping("/{id}/retry") @ResponseStatus(HttpStatus.ACCEPTED)
    public AnalysisTasks.Task retry(@PathVariable String id) throws IOException { return tasks.retry(id); }
    @ExceptionHandler(AnalysisTasks.TaskRejected.class) @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    public Map<String, String> rejected(AnalysisTasks.TaskRejected error) { return Map.of("code", error.code(), "message", error.getMessage()); }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(IllegalArgumentException error) { return Map.of("message", error.getMessage()); }
    @ExceptionHandler(NoSuchFileException.class) @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> missing() { return Map.of("message", "任务不存在或记录无法读取，请从任务列表重新选择。"); }
    @ExceptionHandler(IOException.class) @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> storage() { return Map.of("code", "TASK_STORAGE_UNAVAILABLE", "message", "任务存储不可用，尚未确认提交，请刷新任务列表检查。"); }
}
