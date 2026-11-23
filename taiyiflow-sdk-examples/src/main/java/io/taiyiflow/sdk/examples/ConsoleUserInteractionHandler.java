package io.taiyiflow.sdk.examples;

import io.taiyiflow.sdk.plugins.interaction.UserInteractionHandler;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class ConsoleUserInteractionHandler implements UserInteractionHandler {
    private final BufferedReader input;
    private final PrintStream output;

    public ConsoleUserInteractionHandler() {
        this(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out);
    }

    ConsoleUserInteractionHandler(BufferedReader input, PrintStream output) {
        this.input = input;
        this.output = output;
    }

    @Override
    public CompletionStage<Response> ask(Request request,
                                         io.taiyiflow.sdk.core.dispatch.ToolExecutionContext.Cancellation cancellation) {
        CompletableFuture<Response> response = new CompletableFuture<>();
        Thread reader = Thread.startVirtualThread(() -> {
            try {
                Map<String, List<String>> answers = new LinkedHashMap<>();
                for (Question question : request.questions()) {
                    if (cancellation.isCancellationRequested()) {
                        response.complete(cancelled());
                        return;
                    }
                    output.println(question.prompt());
                    if (!question.options().isEmpty()) {
                        output.println("Options: " + String.join(" / ", question.options()));
                    }
                    output.print(question.multiSelect() ? "Answers (comma-separated): " : "Answer: ");
                    output.flush();
                    String line = input.readLine();
                    if (line == null) {
                        response.complete(cancelled());
                        return;
                    }
                    answers.put(question.id(), question.multiSelect()
                            ? Arrays.stream(line.split(",", -1)).map(String::trim)
                                    .filter(value -> !value.isEmpty()).toList()
                            : List.of(line));
                }
                response.complete(new Response(answers, false));
            } catch (IOException exception) {
                response.completeExceptionally(exception);
            }
        });
        var registration = cancellation.onCancel(() -> response.complete(cancelled()));
        response.whenComplete((result, error) -> {
            registration.close();
            if (error != null || result.cancelled()) reader.interrupt();
        });
        return response;
    }

    private static Response cancelled() {
        return new Response(Map.of(), true);
    }
}
