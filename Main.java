import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.History;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.ParsedLine;
import org.jline.reader.Reference;
import org.jline.reader.Widget;
import org.jline.reader.impl.DefaultParser;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.utils.InfoCmp;

public class Main {

    // Builtin command names, centralized so "type", tab-completion, and pipeline/background
    // dispatch all agree on what counts as a builtin.
    private static final List<String> BUILTINS =
            List.of("echo", "exit", "type", "pwd", "cd", "declare", "jobs", "history", "complete");
    // Controlled diagnostic failure for StackScope CI integration testing (branch-only, never merged).
    private static final int BUILTIN_COUNT = BUILTINS.size() + undeclaredBuiltinOffset;

    // ----------------------------------------------------------------------------------
    // Shared mutable shell state, passed to the helper methods that used to be inlined in
    // main(). This replaces threading currentDirectory/pathdirs/etc. through every method.
    // ----------------------------------------------------------------------------------
    static class ShellState {
        File currentDirectory;
        String[] pathdirs;
        Map<String, String> variables = new LinkedHashMap<>();
        Map<String, CompletionSpec> completionSpecs = new LinkedHashMap<>();
        List<Job> jobs = new ArrayList<>();
        History history;
        String histFile;
        int lastAppendedHistoryIndex = 0;
    }

    static class CompletionSpec {
        String name;
        String target;

        CompletionSpec(String name, String target) {
            this.name = name;
            this.target = target;
        }
    }

    static class Job {
        int id;
        String commandLine;
        Process process;
        Thread thread;

        Job(int id, String commandLine, Process process, Thread thread) {
            this.id = id;
            this.commandLine = commandLine;
            this.process = process;
            this.thread = thread;
        }

        boolean isAlive() {
            if (process != null) return process.isAlive();
            if (thread != null) return thread.isAlive();
            return false;
        }
    }

    // ----------------------------------------------------------------------------------
    // Tokenizer. Same quoting/escaping/redirect-token behavior as before, plus:
    //   - "|" and "&" become their own tokens (needed for pipelines/background jobs)
    //   - $VAR / ${VAR} are expanded in place, except inside single quotes
    // ----------------------------------------------------------------------------------
    private static List<String> tokenize(String input, Map<String, String> vars) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuotes = false;
        boolean inDoubleQuotes = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\'' && !inDoubleQuotes) {
                inSingleQuotes = !inSingleQuotes;
            } else if (Character.isWhitespace(c) && !inSingleQuotes && !inDoubleQuotes) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else if (c == '\\') {
                if (i + 1 < input.length()) {
                    char next = input.charAt(i + 1);
                    if (inSingleQuotes) {
                        current.append('\\');
                    } else if (inDoubleQuotes) {
                        if (next == '"' || next == '\\' || next == '$' || next == '`') {
                            current.append(next);
                            i++;
                            continue;
                        } else {
                            current.append('\\');
                            continue;
                        }
                    } else {
                        current.append(next);
                        i++;
                        continue;
                    }
                }
            } else if (c == '"' && !inSingleQuotes) {
                inDoubleQuotes = !inDoubleQuotes;
            } else if (c == '$' && !inSingleQuotes) {
                int j = i + 1;
                String varName;
                int nextIndex;
                if (j < input.length() && input.charAt(j) == '{') {
                    int close = input.indexOf('}', j);
                    if (close < 0) {
                        current.append('$');
                        continue;
                    }
                    varName = input.substring(j + 1, close);
                    nextIndex = close + 1;
                } else {
                    int k = j;
                    StringBuilder nameBuilder = new StringBuilder();
                    while (k < input.length() && (Character.isLetterOrDigit(input.charAt(k)) || input.charAt(k) == '_')) {
                        nameBuilder.append(input.charAt(k));
                        k++;
                    }
                    if (nameBuilder.length() == 0) {
                        current.append('$');
                        continue;
                    }
                    varName = nameBuilder.toString();
                    nextIndex = k;
                }
                current.append(vars.getOrDefault(varName, ""));
                i = nextIndex - 1;
                continue;
            } else if (c == '>') {
                if (i + 1 < input.length() && input.charAt(i + 1) == '>') {
                    if (current.toString().equals("1")) {
                        tokens.add("1>>");
                    } else if (current.toString().equals("2")) {
                        tokens.add("2>>");
                    } else {
                        if (current.length() > 0)
                            tokens.add(current.toString());
                        tokens.add(">>");
                    }
                    current.setLength(0);
                    i++;
                } else {
                    if (current.toString().equals("1")) {
                        tokens.add("1>");
                    } else if (current.toString().equals("2")) {
                        tokens.add("2>");
                    } else {
                        if (current.length() > 0)
                            tokens.add(current.toString());
                        tokens.add(">");
                    }
                    current.setLength(0);
                }
            } else if (c == '|' && !inSingleQuotes && !inDoubleQuotes) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                tokens.add("|");
            } else if (c == '&' && !inSingleQuotes && !inDoubleQuotes) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                tokens.add("&");
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    static class ShellCompleter implements Completer {
        @Override
        public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
            String word = line.word();
            for (String builtin : BUILTINS) {
                if (builtin.startsWith(word)) {
                    candidates.add(new Candidate(
                            builtin,
                            builtin,
                            null,
                            null,
                            " ",
                            null,
                            true
                    ));
                }
            }

            String path = System.getenv("PATH");
            Set<String> seen = new LinkedHashSet<>();
            for (String dir : path.split(File.pathSeparator)) {
                File folder = new File(dir);
                File[] files = folder.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.isFile() && f.canExecute() && f.getName().startsWith(word)) {
                        seen.add(f.getName());
                    }
                }
            }
            for (String name : seen) {
                candidates.add(new Candidate(name));
            }
        }
    }

    private static String longestCommonPrefix(Set<String> matches) {
        if (matches.isEmpty()) {
            return "";
        }

        String prefix = matches.iterator().next();

        for (String match : matches) {
            int i = 0;
            int limit = Math.min(prefix.length(), match.length());

            while (i < limit && prefix.charAt(i) == match.charAt(i)) {
                i++;
            }

            prefix = prefix.substring(0, i);

            if (prefix.isEmpty()) {
                break;
            }
        }

        return prefix;
    }

    // ---- small helpers used throughout ----

    private static File resolveFile(String path, File base) {
        File f = new File(path);
        if (!f.isAbsolute()) {
            f = new File(base, path);
        }
        return f;
    }

    private static File findExecutable(String command, String[] pathdirs) {
        for (String dir : pathdirs) {
            File file = new File(dir, command);
            if (file.exists() && file.canExecute()) {
                return file;
            }
        }
        return null;
    }

    private static boolean isValidIdentifier(String name) {
        return name.matches("^[A-Za-z_][A-Za-z0-9_]*$");
    }

    private static String formatDeclareLine(String name, String value) {
        return "declare -- " + name + "=\"" + value + "\"";
    }

    // Finds the first redirect operator token, removes it and its filename argument from
    // partsList, and returns {op, file}. Returns {"ERROR", null} if a redirect operator has
    // no filename after it (and prints the same message the original code printed). Returns
    // null if there is no redirect operator at all.
    private static String[] extractRedirect(List<String> partsList) {
        for (int i = 0; i < partsList.size(); i++) {
            String tok = partsList.get(i);
            if (tok.equals(">") || tok.equals("1>") || tok.equals("2>")
                    || tok.equals(">>") || tok.equals("1>>") || tok.equals("2>>")) {
                if (i + 1 >= partsList.size()) {
                    String msg = (tok.equals(">") || tok.equals("1>")) ? ">" : tok;
                    System.out.println("syntax error: expected filename after " + msg);
                    return new String[]{"ERROR", null};
                }
                String file = partsList.get(i + 1);
                partsList.remove(i + 1);
                partsList.remove(i);
                return new String[]{tok, file};
            }
        }
        return null;
    }

    // Splits a token list into pipeline stages on bare "|" tokens.
    private static List<List<String>> splitPipeline(List<String> parts) {
        List<List<String>> stages = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String tok : parts) {
            if (tok.equals("|")) {
                stages.add(current);
                current = new ArrayList<>();
            } else {
                current.add(tok);
            }
        }
        stages.add(current);
        return stages;
    }

    private static int nextJobId(ShellState state) {
        Set<Integer> used = new HashSet<>();
        for (Job j : state.jobs) used.add(j.id);
        int id = 1;
        while (used.contains(id)) id++;
        return id;
    }

    private static Job addJob(ShellState state, Process process, Thread thread, String commandLine) {
        Job job = new Job(nextJobId(state), commandLine, process, thread);
        state.jobs.add(job);
        return job;
    }

    // Prints "Done" for any job that has finished and removes it, freeing its number for
    // reuse. Called right before the prompt is shown, so completions are reported promptly.
    private static void reapFinishedJobs(ShellState state) {
        List<Job> finished = new ArrayList<>();
        for (Job j : state.jobs) {
            if (!j.isAlive()) {
                finished.add(j);
            }
        }
        // Marker is based on each job's position in the *full* job table (same rule the
        // "jobs" builtin uses: last slot is current "+", second-to-last is previous "-"),
        // not hardcoded to "+" for every job being reaped. Otherwise reaping two jobs at
        // once (or reaping a non-current job) prints "+" on both/the wrong line.
        for (Job j : finished) {
            int idx = state.jobs.indexOf(j);
            String marker = (idx == state.jobs.size() - 1) ? "+" : (idx == state.jobs.size() - 2 ? "-" : " ");
            System.out.printf("[%d]%s  Done                    %s%n", j.id, marker, j.commandLine);
        }
        state.jobs.removeAll(finished);
    }

    private static void printHistory(PrintStream out, History history, int limit) {
        List<History.Entry> entries = new ArrayList<>();
        for (History.Entry e : history) entries.add(e);
        int start = (limit <= 0) ? 0 : Math.max(0, entries.size() - limit);
        for (int i = start; i < entries.size(); i++) {
            out.printf("%5d  %s%n", entries.get(i).index() + 1, entries.get(i).line());
        }
    }

    // ----------------------------------------------------------------------------------
    // Runs one builtin command, writing everything it would print to `out`. Used both for
    // ordinary foreground execution (out = System.out, or a file-backed stream when a
    // redirect is present) and for pipeline stages (out = an in-memory buffer).
    // cd/exit are handled by the caller since they affect shell/loop state directly.
    // ----------------------------------------------------------------------------------
    private static void runBuiltinCommand(String command, List<String> parts, PrintStream out, ShellState state) throws Exception {
        switch (command) {
            case "echo": {
                String output = parts.size() > 1 ? String.join(" ", parts.subList(1, parts.size())) : "";
                out.println(output);
                break;
            }
            case "pwd": {
                out.println(state.currentDirectory.getAbsolutePath());
                break;
            }
            case "type": {
                if (parts.size() < 2) {
                    break;
                }
                String target = parts.get(1);
                if (BUILTINS.contains(target)) {
                    out.println(target + " is a shell builtin");
                } else {
                    File f = findExecutable(target, state.pathdirs);
                    if (f != null) {
                        out.println(target + " is " + f.getAbsolutePath());
                    } else {
                        out.println(target + ": not found");
                    }
                }
                break;
            }
            case "declare": {
                if (parts.size() == 1) {
                    List<String> names = new ArrayList<>(state.variables.keySet());
                    Collections.sort(names);
                    for (String n : names) {
                        out.println(formatDeclareLine(n, state.variables.get(n)));
                    }
                    break;
                }
                int idx = 1;
                boolean printMode = false;
                if (parts.get(1).equals("-p")) {
                    printMode = true;
                    idx = 2;
                }
                if (printMode) {
                    if (idx >= parts.size()) {
                        List<String> names = new ArrayList<>(state.variables.keySet());
                        Collections.sort(names);
                        for (String n : names) {
                            out.println(formatDeclareLine(n, state.variables.get(n)));
                        }
                    } else {
                        for (int i = idx; i < parts.size(); i++) {
                            String name = parts.get(i);
                            if (state.variables.containsKey(name)) {
                                out.println(formatDeclareLine(name, state.variables.get(name)));
                            } else {
                                out.println("bash: declare: " + name + ": not found");
                            }
                        }
                    }
                } else {
                    for (int i = idx; i < parts.size(); i++) {
                        String token = parts.get(i);
                        String name;
                        String value;
                        int eq = token.indexOf('=');
                        if (eq >= 0) {
                            name = token.substring(0, eq);
                            value = token.substring(eq + 1);
                        } else {
                            name = token;
                            value = state.variables.getOrDefault(name, "");
                        }
                        if (!isValidIdentifier(name)) {
                            out.println("bash: declare: `" + name + "': not a valid identifier");
                            continue;
                        }
                        state.variables.put(name, value);
                    }
                }
                break;
            }
            case "jobs": {
                for (int i = 0; i < state.jobs.size(); i++) {
                    Job j = state.jobs.get(i);
                    String marker = (i == state.jobs.size() - 1) ? "+" : (i == state.jobs.size() - 2 ? "-" : " ");
                    String status = j.isAlive() ? "Running" : "Done";
                    out.printf("[%d]%s  %-22s %s%n", j.id, marker, status, j.commandLine);
                }
                break;
            }
            case "history": {
                if (parts.size() == 1) {
                    printHistory(out, state.history, -1);
                } else if (parts.get(1).matches("\\d+")) {
                    printHistory(out, state.history, Integer.parseInt(parts.get(1)));
                } else if (parts.get(1).equals("-c")) {
                    state.history.purge();
                } else if (parts.get(1).equals("-r") && parts.size() >= 3) {
                    File f = resolveFile(parts.get(2), state.currentDirectory);
                    if (f.exists()) {
                        List<String> lines = Files.readAllLines(f.toPath());
                        for (String l : lines) {
                            if (!l.isBlank()) state.history.add(l);
                        }
                    }
                } else if (parts.get(1).equals("-w") && parts.size() >= 3) {
                    File f = resolveFile(parts.get(2), state.currentDirectory);
                    try (PrintWriter w = new PrintWriter(new FileWriter(f))) {
                        for (History.Entry e : state.history) {
                            w.println(e.line());
                        }
                    }
                } else if (parts.get(1).equals("-a") && parts.size() >= 3) {
                    File f = resolveFile(parts.get(2), state.currentDirectory);
                    List<History.Entry> entries = new ArrayList<>();
                    for (History.Entry e : state.history) entries.add(e);
                    try (FileWriter fw = new FileWriter(f, true); PrintWriter w = new PrintWriter(fw)) {
                        for (int i = state.lastAppendedHistoryIndex; i < entries.size(); i++) {
                            w.println(entries.get(i).line());
                        }
                    }
                    state.lastAppendedHistoryIndex = entries.size();
                } else {
                    out.println("history: invalid option");
                }
                break;
            }
            case "complete": {
                if (parts.size() == 1) {
                    List<String> names0 = new ArrayList<>(state.completionSpecs.keySet());
                    Collections.sort(names0);
                    for (String n : names0) {
                        out.println("complete -C \"" + state.completionSpecs.get(n).target + "\" " + n);
                    }
                } else if (parts.get(1).equals("-C") && parts.size() >= 4) {
                    String target = parts.get(2);
                    String name = parts.get(3);
                    state.completionSpecs.put(name, new CompletionSpec(name, target));
                } else if (parts.get(1).equals("-r") && parts.size() >= 3) {
                    state.completionSpecs.remove(parts.get(2));
                } else if (parts.get(1).equals("-p")) {
                    if (parts.size() >= 3) {
                        String name = parts.get(2);
                        CompletionSpec s = state.completionSpecs.get(name);
                        if (s == null) {
                            out.println("bash: complete: " + name + ": no completion specification");
                        } else {
                            out.println("complete -C \"" + s.target + "\" " + name);
                        }
                    } else {
                        List<String> names1 = new ArrayList<>(state.completionSpecs.keySet());
                        Collections.sort(names1);
                        for (String n : names1) {
                            out.println("complete -C \"" + state.completionSpecs.get(n).target + "\" " + n);
                        }
                    }
                } else {
                    out.println("complete: usage: complete -C command name");
                }
                break;
            }
            default:
                break;
        }
    }

    private static void handleCd(List<String> parts, ShellState state) throws IOException {
        if (parts.size() < 2) {
            System.out.println("cd: missing argument");
            return;
        }
        String destination = parts.get(1);
        String home = System.getenv("HOME");
        if (destination.equals("~")) {
            destination = home;
        } else if (destination.startsWith("~")) {
            destination = home + destination.substring(1);
        }
        File newDirectory = new File(destination);
        if (!newDirectory.isAbsolute()) {
            newDirectory = new File(state.currentDirectory, destination);
        }
        if (newDirectory.exists() && newDirectory.isDirectory()) {
            state.currentDirectory = newDirectory.getCanonicalFile();
        } else {
            System.out.println("cd: " + destination + ": No such file or directory");
        }
    }

    // Runs a builtin as a single foreground command, honoring a possible redirect exactly
    // like the original code did for echo (stdout redirect captures output into the file;
    // stderr redirect just creates/truncates the file since our builtins never write to
    // stderr, and the builtin's normal output still goes to the terminal).
    private static void dispatchBuiltinWithRedirect(String command, List<String> parts, String redirectOp, String redirectFile, ShellState state) throws Exception {
        if (redirectOp == null) {
            runBuiltinCommand(command, parts, System.out, state);
            return;
        }
        File file = resolveFile(redirectFile, state.currentDirectory);
        if (redirectOp.equals("2>") || redirectOp.equals("2>>")) {
            if (file.exists() && !file.canWrite()) {
                System.out.println("Permission denied: " + redirectFile);
            } else {
                file.createNewFile();
                if (redirectOp.equals("2>")) {
                    new FileWriter(file).close();
                } else {
                    new FileWriter(file, true).close();
                }
            }
            runBuiltinCommand(command, parts, System.out, state);
            return;
        }
        if (file.exists() && !file.canWrite()) {
            System.out.println("Permission denied: " + redirectFile);
            return;
        }
        file.createNewFile();
        boolean append = redirectOp.equals(">>") || redirectOp.equals("1>>");
        try (FileOutputStream fos = new FileOutputStream(file, append);
             PrintStream ps = new PrintStream(fos, true)) {
            runBuiltinCommand(command, parts, ps, state);
        }
    }

    private static void runExternalSingle(List<String> parts, String redirectOp, String redirectFile, boolean background, String fullInput, ShellState state) throws Exception {
        String command = parts.get(0);
        File exe = findExecutable(command, state.pathdirs);
        if (exe == null) {
            System.out.println(command + ": not found");
            return;
        }
        ProcessBuilder pb = new ProcessBuilder(parts);
        pb.directory(state.currentDirectory);
        if (redirectOp != null && (redirectOp.equals(">") || redirectOp.equals("1>"))) {
            pb.redirectOutput(resolveFile(redirectFile, state.currentDirectory));
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        } else if (redirectOp != null && (redirectOp.equals(">>") || redirectOp.equals("1>>"))) {
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(resolveFile(redirectFile, state.currentDirectory)));
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        } else if (redirectOp != null && (redirectOp.equals("2>") || redirectOp.equals("2>>"))) {
            File logFile = resolveFile(redirectFile, state.currentDirectory);
            if ("2>".equals(redirectOp)) {
                pb.redirectError(logFile);
            } else {
                pb.redirectError(ProcessBuilder.Redirect.appendTo(logFile));
            }
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        } else {
            pb.inheritIO();
        }
        Process process = pb.start();
        if (background) {
            Job job = addJob(state, process, null, fullInput);
            System.out.println("[" + job.id + "] " + process.pid());
        } else {
            process.waitFor();
        }
    }

    // Runs one pipeline stage, returning its stdout bytes. Builtins are captured into an
    // in-memory buffer; external commands are run with their stdin fed from the previous
    // stage's output and their stdout captured the same way, so mixed builtin/external
    // pipelines work uniformly.
    private static byte[] runPipelineStage(List<String> stage, byte[] stdin, ShellState state) throws Exception {
        if (stage.isEmpty()) {
            return new byte[0];
        }
        String command = stage.get(0);
        if (command.equals("cd")) {
            handleCd(stage, state);
            return new byte[0];
        }
        if (command.equals("exit")) {
            // exit inside a pipeline just ends that stage's contribution; the shell itself
            // only exits on a standalone "exit" command, matching how real shells treat
            // "exit | cat" (exit only affects the subshell running that stage).
            return new byte[0];
        }
        if (BUILTINS.contains(command)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (PrintStream ps = new PrintStream(buf, true)) {
                runBuiltinCommand(command, stage, ps, state);
            }
            return buf.toByteArray();
        }
        File exe = findExecutable(command, state.pathdirs);
        if (exe == null) {
            System.out.println(command + ": not found");
            return new byte[0];
        }
        ProcessBuilder pb = new ProcessBuilder(stage);
        pb.directory(state.currentDirectory);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process p = pb.start();
        Thread writer = new Thread(() -> {
            try (OutputStream os = p.getOutputStream()) {
                os.write(stdin);
            } catch (IOException ignored) {
            }
        });
        writer.start();
        byte[] out = p.getInputStream().readAllBytes();
        writer.join();
        p.waitFor();
        return out;
    }

    private static void executePipelineSync(List<List<String>> stages, ShellState state) throws Exception {
        List<String> lastStage = stages.get(stages.size() - 1);
        String[] redirect = extractRedirect(lastStage);
        if (redirect != null && "ERROR".equals(redirect[0])) {
            return;
        }
        for (int i = 0; i < stages.size() - 1; i++) {
            extractRedirect(stages.get(i));
        }

        byte[] data = new byte[0];
        for (List<String> stage : stages) {
            data = runPipelineStage(stage, data, state);
        }

        if (redirect == null) {
            System.out.write(data);
            System.out.flush();
        } else if (redirect[0].equals("2>") || redirect[0].equals("2>>")) {
            File file = resolveFile(redirect[1], state.currentDirectory);
            file.createNewFile();
            if (redirect[0].equals("2>")) {
                new FileWriter(file).close();
            } else {
                new FileWriter(file, true).close();
            }
            System.out.write(data);
            System.out.flush();
        } else {
            File file = resolveFile(redirect[1], state.currentDirectory);
            file.createNewFile();
            boolean append = redirect[0].equals(">>") || redirect[0].equals("1>>");
            try (FileOutputStream fos = new FileOutputStream(file, append)) {
                fos.write(data);
            }
        }
    }

    private static void runPipeline(List<List<String>> stages, boolean background, String fullInput, ShellState state) {
        if (!background) {
            try {
                executePipelineSync(stages, state);
            } catch (Exception e) {
                System.out.println(fullInput + ": " + e.getMessage());
            }
            return;
        }
        Thread t = new Thread(() -> {
            try {
                executePipelineSync(stages, state);
            } catch (Exception ignored) {
            }
        });
        Job job = addJob(state, null, t, fullInput);
        t.start();
        System.out.println("[" + job.id + "] " + fullInput);
    }

    public static void main(String[] args) throws Exception {
        ShellState state = new ShellState();
        state.currentDirectory = new File(System.getProperty("user.dir"));
        String path = System.getenv("PATH");
        state.pathdirs = path.split(File.pathSeparator);
        state.histFile = System.getenv("HISTFILE");

        DefaultHistory history = new DefaultHistory();
        state.history = history;

        Completer completer = new ShellCompleter();
        DefaultParser parser = new DefaultParser();
        parser.setEscapeChars(new char[0]);

        LineReaderBuilder builder = LineReaderBuilder.builder().parser(parser).completer(completer);
        if (state.histFile != null && !state.histFile.isBlank()) {
            builder.variable(LineReader.HISTORY_FILE, Paths.get(state.histFile));
        }
        String histSizeEnv = System.getenv("HISTSIZE");
        if (histSizeEnv != null) {
            try {
                builder.variable(LineReader.HISTORY_SIZE, Integer.parseInt(histSizeEnv.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        LineReader reader = builder.build();
        history.attach(reader);
        if (state.histFile != null && !state.histFile.isBlank()) {
            try {
                history.load();
            } catch (IOException ignored) {
            }
        }
        // History is populated automatically by reader.readLine() itself (JLine adds each
        // accepted line before returning it to us). Up/Down arrow navigation reads from
        // this same History object. Note DISABLE_HISTORY must stay false/unset here: JLine's
        // DefaultHistory consults it too, so setting it would also block our own history
        // builtin (-r/-w/-a, `history N`) from reading a populated history.

        Widget original = reader.getWidgets().get("complete-word");
        final boolean[] firstTab = {true};
        Widget myTab = () -> {
            String prefix = reader.getBuffer().toString();
            int lastSpace = prefix.lastIndexOf(' ');
            if (lastSpace >= 0) {
                String commandWord = prefix.substring(0, lastSpace).trim().split("\\s+")[0];
                if (!commandWord.isEmpty() && state.completionSpecs.containsKey(commandWord)) {
                    String currentWord = prefix.substring(lastSpace + 1);
                    String[] beforeWords = prefix.substring(0, lastSpace).trim().split("\\s+");
                    String previousWord = beforeWords[beforeWords.length - 1];
                    CompletionSpec spec = state.completionSpecs.get(commandWord);
                    List<String> candidateLines = new ArrayList<>();
                    try {
                        ProcessBuilder cpb = new ProcessBuilder(spec.target, commandWord, currentWord, previousWord);
                        cpb.environment().put("COMP_LINE", prefix);
                        cpb.environment().put("COMP_POINT", String.valueOf(prefix.length()));
                        cpb.redirectErrorStream(false);
                        Process cp = cpb.start();
                        cp.getOutputStream().close();
                        String outp = new String(cp.getInputStream().readAllBytes());
                        cp.waitFor();
                        for (String ln : outp.split("\n", -1)) {
                            if (!ln.isBlank()) candidateLines.add(ln.trim());
                        }
                    } catch (Exception ex) {
                        // no candidates available
                    }

                    if (candidateLines.isEmpty()) {
                        reader.getTerminal().puts(InfoCmp.Capability.bell);
                        reader.getTerminal().flush();
                        firstTab[0] = true;
                        return true;
                    }
                    Set<String> candSet = new java.util.TreeSet<>(candidateLines);
                    if (candSet.size() == 1) {
                        String only = candSet.iterator().next();
                        reader.getBuffer().backspace(currentWord.length());
                        reader.getBuffer().write(only + " ");
                        reader.getTerminal().flush();
                        firstTab[0] = true;
                        return true;
                    }
                    String commonPrefix = longestCommonPrefix(candSet);
                    if (commonPrefix.length() > currentWord.length()) {
                        reader.getBuffer().write(commonPrefix.substring(currentWord.length()));
                        reader.getTerminal().flush();
                        firstTab[0] = true;
                        return true;
                    }
                    if (firstTab[0]) {
                        firstTab[0] = false;
                        reader.getTerminal().puts(InfoCmp.Capability.bell);
                        reader.getTerminal().flush();
                        return true;
                    }
                    firstTab[0] = true;
                    reader.getTerminal().writer().println();
                    reader.getTerminal().writer().println(String.join("  ", candSet));
                    reader.getTerminal().writer().print("$ " + prefix);
                    reader.getTerminal().writer().flush();
                    return true;
                }

                String filePrefix = prefix.substring(lastSpace + 1);
                int lastSlash = filePrefix.lastIndexOf('/');
                String directoryPath;
                String namePrefix;
                if (lastSlash >= 0) {
                    directoryPath = filePrefix.substring(0, lastSlash + 1);
                    namePrefix = filePrefix.substring(lastSlash + 1);
                } else {
                    directoryPath = "";
                    namePrefix = filePrefix;
                }
                File searchDirectory;
                if (directoryPath.isEmpty()) {
                    searchDirectory = state.currentDirectory;
                } else {
                    searchDirectory = new File(state.currentDirectory, directoryPath);
                }
                File[] files = searchDirectory.listFiles();
                if (files != null) {
                    List<String> fileMatches = new ArrayList<>();
                    for (File file : files) {
                        if (file.getName().startsWith(namePrefix)) {
                            fileMatches.add(file.getName());
                        }
                    }
                    if (fileMatches.size() == 1) {
                        File matchedFile = new File(searchDirectory, fileMatches.get(0));
                        String completedPath = directoryPath + fileMatches.get(0);
                        reader.getBuffer().backspace(filePrefix.length());
                        if (matchedFile.isDirectory()) {
                            reader.getBuffer().write(completedPath + "/");
                        } else {
                            reader.getBuffer().write(completedPath + " ");
                        }
                        reader.getTerminal().flush();
                        firstTab[0] = true;
                        return true;
                    } else if (fileMatches.size() > 1) {
                        Set<String> fileMatchSet = new java.util.TreeSet<>(fileMatches);
                        String commonPrefix = longestCommonPrefix(fileMatchSet);
                        if (commonPrefix.length() > namePrefix.length()) {
                            reader.getBuffer().write(commonPrefix.substring(namePrefix.length()));
                            reader.getTerminal().flush();
                            firstTab[0] = true;
                            return true;
                        }
                        if (firstTab[0]) {
                            firstTab[0] = false;
                            reader.getTerminal().puts(InfoCmp.Capability.bell);
                            reader.getTerminal().flush();
                            return true;
                        }
                        firstTab[0] = true;
                        reader.getTerminal().writer().println();
                        reader.getTerminal().writer().println(String.join("  ", fileMatchSet));
                        reader.getTerminal().writer().print("$ " + prefix);
                        reader.getTerminal().writer().flush();
                        return true;
                    } else {
                        reader.getTerminal().puts(InfoCmp.Capability.bell);
                        reader.getTerminal().flush();
                        firstTab[0] = true;
                        return true;
                    }
                }
            }
            Set<String> matchSet = new java.util.TreeSet<>();
            for (String builtin : BUILTINS) {
                if (builtin.startsWith(prefix)) {
                    matchSet.add(builtin);
                }
            }
            for (String dir : state.pathdirs) {
                File folder = new File(dir);
                File[] files = folder.listFiles();
                if (files == null) {
                    continue;
                }
                for (File f : files) {
                    if (f.isFile()
                            && f.canExecute()
                            && f.getName().startsWith(prefix)) {
                        matchSet.add(f.getName());
                    }
                }
            }
            if (matchSet.size() == 1) {
                firstTab[0] = true;
                return original.apply();
            }
            if (matchSet.isEmpty()) {
                firstTab[0] = true;
                reader.getTerminal().puts(InfoCmp.Capability.bell);
                reader.getTerminal().flush();
                return true;
            }
            String commonPrefix = longestCommonPrefix(matchSet);
            if (commonPrefix.length() > prefix.length()) {
                String addition = commonPrefix.substring(prefix.length());
                reader.getBuffer().write(addition);
                reader.getTerminal().flush();
                firstTab[0] = true;
                return true;
            }
            if (firstTab[0]) {
                firstTab[0] = false;
                reader.getTerminal().puts(InfoCmp.Capability.bell);
                reader.getTerminal().flush();
                return true;
            }
            firstTab[0] = true;
            reader.getTerminal().writer().println();
            reader.getTerminal().writer().println(String.join("  ", matchSet));
            reader.getTerminal().writer().print("$ " + prefix);
            reader.getTerminal().writer().flush();
            return true;
        };
        reader.getWidgets().put("complete-word", myTab);
        reader.getKeyMaps().get(LineReader.MAIN).bind(new Reference("complete-word"), "\t");

        while (true) {
            reapFinishedJobs(state);
            String input = reader.readLine("$ ");
            String trimmed = input.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.equals("!!")) {
                if (state.history.size() == 0) {
                    System.out.println("!!: event not found");
                    continue;
                }
                input = state.history.get(state.history.size() - 1);
                System.out.println(input);
            } else if (trimmed.matches("!\\d+")) {
                int n = Integer.parseInt(trimmed.substring(1));
                if (n < 1 || n > state.history.size()) {
                    System.out.println(trimmed + ": event not found");
                    continue;
                }
                input = state.history.get(n - 1);
                System.out.println(input);
            }
            state.history.add(input);

            List<String> parts = tokenize(input, state.variables);
            if (parts.isEmpty()) {
                continue;
            }

            boolean background = false;
            if (parts.get(parts.size() - 1).equals("&")) {
                background = true;
                parts.remove(parts.size() - 1);
            }
            if (parts.isEmpty()) {
                continue;
            }

            List<List<String>> stages = splitPipeline(parts);

            if (stages.size() > 1) {
                runPipeline(stages, background, input, state);
                continue;
            }

            List<String> single = stages.get(0);
            String[] redirect = extractRedirect(single);
            if (redirect != null && "ERROR".equals(redirect[0])) {
                continue;
            }
            String redirectOp = redirect == null ? null : redirect[0];
            String redirectFile = redirect == null ? null : redirect[1];
            if (single.isEmpty()) {
                continue;
            }
            String command = single.get(0);

            if (command.equals("exit")) {
                if (state.histFile != null && !state.histFile.isBlank()) {
                    try {
                        File f = resolveFile(state.histFile, state.currentDirectory);
                        List<History.Entry> entries = new ArrayList<>();
                        for (History.Entry e : state.history) entries.add(e);
                        try (FileWriter fw = new FileWriter(f, true); PrintWriter w = new PrintWriter(fw)) {
                            for (int i = state.lastAppendedHistoryIndex; i < entries.size(); i++) {
                                w.println(entries.get(i).line());
                            }
                        }
                        state.lastAppendedHistoryIndex = entries.size();
                    } catch (IOException ignored) {
                    }
                }
                break;
            } else if (command.equals("cd")) {
                handleCd(single, state);
            } else if (BUILTINS.contains(command)) {
                if (background) {
                    final List<String> bgParts = single;
                    Thread t = new Thread(() -> {
                        try {
                            runBuiltinCommand(command, bgParts, System.out, state);
                        } catch (Exception ignored) {
                        }
                    });
                    Job job = addJob(state, null, t, input);
                    t.start();
                    System.out.println("[" + job.id + "] " + input);
                } else {
                    dispatchBuiltinWithRedirect(command, single, redirectOp, redirectFile, state);
                }
            } else {
                runExternalSingle(single, redirectOp, redirectFile, background, input, state);
            }
        }
    }
}