package guru.kumo.operator.tool;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

public class TodoWriteTool {
    private final TodoWriteTool.TodoEventHandler todoListConsumer;

    @FunctionalInterface
    public interface TodoEventHandler {
        void handle(TodoWriteTool.Todos todos);
    }

    protected TodoWriteTool(TodoWriteTool.TodoEventHandler todoListConsumer) {
        this.todoListConsumer = todoListConsumer;
    }

    // @formatter:off
    @Tool(name = "TodoWrite", description = """
		Use this tool to create and manage a structured task list for your current session. This helps you track progress, organize complex tasks, and demonstrate thoroughness to the user.
		It also helps the user understand the progress of the task and overall progress of their requests.

		## When to Use This Tool
		Use this tool proactively in these scenarios:

		1. Complex multi-step tasks - When a task requires 3 or more distinct steps or actions
		2. Non-trivial and complex tasks - Tasks that require careful planning or multiple operations
		3. User explicitly requests todo list - When the user directly asks you to use the todo list
		4. User provides multiple tasks - When users provide a list of things to be done (numbered or comma-separated)
		5. After receiving new instructions - Immediately capture user requirements as todos
		6. When you start working on a task - Mark it as in_progress BEFORE beginning work. Ideally you should only have one todo as in_progress at a time
		7. After completing a task - Mark it as completed and add any new follow-up tasks discovered during implementation

		## When NOT to Use This Tool

		Skip using this tool when:
		1. There is only a single, straightforward task
		2. The task is trivial and tracking it provides no organizational benefit
		3. The task can be completed in less than 3 trivial steps
		4. The task is purely conversational or informational

		NOTE that you should not use this tool if there is only one trivial task to do. In this case you are better off just doing the task directly.

		## Validation Rules

		The tool validates the following:
		- Only ONE task can be in_progress at a time
		- Task content and activeForm must not be empty or blank
		- All tasks must have valid status values (pending, in_progress, completed)


		## Task States and Management

		1. **Task States**: Use these states to track progress:
		- pending: Task not yet started
		- in_progress: Currently working on (limit to ONE task at a time)
		- completed: Task finished successfully

		**IMPORTANT**: Task descriptions must have two forms:
		- content: The imperative form describing what needs to be done (e.g., "Run tests", "Build the project")
		- activeForm: The present continuous form shown during execution (e.g., "Running tests", "Building the project")

		2. **Task Management**:
		- Update task status in real-time as you work
		- Mark tasks complete IMMEDIATELY after finishing (don't batch completions)
		- Exactly ONE task must be in_progress at any time (not less, not more)
		- Complete current tasks before starting new ones
		- Remove tasks that are no longer relevant from the list entirely

		3. **Task Completion Requirements**:
		- ONLY mark a task as completed when you have FULLY accomplished it
		- If you encounter errors, blockers, or cannot finish, keep the task as in_progress
		- When blocked, create a new task describing what needs to be resolved
		- Never mark a task as completed if:
			- Tests are failing
			- Implementation is partial
			- You encountered unresolved errors
			- You couldn't find necessary files or dependencies

		4. **Task Breakdown**:
		- Create specific, actionable items
		- Break complex tasks into smaller, manageable steps
		- Use clear, descriptive task names
		- Always provide both forms:
			- content: "Fix authentication bug"
			- activeForm: "Fixing authentication bug"

		When in doubt, use this tool. Being proactive with task management demonstrates attentiveness and ensures you complete all requirements successfully.
		""")
	// @formatter:on
    public String todoWrite(@ToolParam(description = "The list of todo items") List<Todos.TodoItem> todos) {
        validateTodos(new Todos(todos));
        this.todoListConsumer.handle(new Todos(todos));
        return "Todos have been modified successfully. Ensure that you continue to use the todo list to track your progress. Please proceed with the current tasks if applicable";
    }

    /**
     * Validates the todo list according to the following rules: - Only one task can be
     * in_progress at a time - Task content and activeForm must not be empty or blank -
     * All tasks must have valid status values
     *
     * @param todos the todo list to validate
     * @throws IllegalArgumentException if validation fails
     */
    private void validateTodos(TodoWriteTool.Todos todos) {
        if (todos == null || todos.todos() == null) {
            throw new IllegalArgumentException("Todos cannot be null");
        }

        List<TodoWriteTool.Todos.TodoItem> items = todos.todos();

        // Validate each task first (before counting in_progress tasks)
        for (int i = 0; i < items.size(); i++) {
            TodoWriteTool.Todos.TodoItem item = items.get(i);

            if (item == null) {
                throw new IllegalArgumentException("Task at index " + i + " is null");
            }

            if (item.content() == null || item.content().isBlank()) {
                throw new IllegalArgumentException(
                        "Task at index " + i + " has empty or blank content. All tasks must have meaningful content.");
            }

            if (item.activeForm() == null || item.activeForm().isBlank()) {
                throw new IllegalArgumentException("Task at index " + i + " has empty or blank activeForm. "
                        + "All tasks must have an activeForm (present continuous tense).");
            }

            if (item.status() == null) {
                throw new IllegalArgumentException("Task at index " + i
                        + " has null status. Status must be one of: pending, in_progress, completed");
            }
        }

        // Count in_progress tasks after validating all items
        long inProgressCount = items.stream().filter(item -> item.status() == TodoWriteTool.Todos.Status.in_progress).count();

        if (inProgressCount > 1) {
            throw new IllegalArgumentException("Only ONE task can be in_progress at a time. Found " + inProgressCount
                    + " in_progress tasks. " + "Please mark the current task as completed before starting a new one.");
        }
    }

    public record Todos(@JsonProperty("todos") List<TodoWriteTool.Todos.TodoItem> todos) {
        public record TodoItem(
				@ToolParam(description = "The content of this Todo item")  @JsonProperty("content") String content,
				@ToolParam(description = "The status of this Todo item") @JsonProperty("status") TodoWriteTool.Todos.Status status,
				@ToolParam(description = "The activeForm of this Todo item (present continuous tense)") @JsonProperty("activeForm") String activeForm) {
        }

        public enum Status {
            pending, in_progress, completed
        }
    }

    public static TodoWriteTool.Builder builder() {
        return new TodoWriteTool.Builder();
    }

    public static class Builder {
        private TodoWriteTool.TodoEventHandler todoEventHandler;

        public TodoWriteTool.Builder todoEventHandler(TodoWriteTool.TodoEventHandler todoEventHandler) {
            this.todoEventHandler = todoEventHandler;
            return this;
        }

        public TodoWriteTool build() {
            return new TodoWriteTool(this.todoEventHandler);
        }
    }
}
