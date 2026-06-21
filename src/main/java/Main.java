import java.io.*;
import java.util.*;

public class Main {

    private static File currentDirectory = new File(System.getProperty("user.dir"));
    private static final List<Job> jobTable = new ArrayList<>();
    private static final Set<String> BUILTINS = new HashSet<>(Arrays.asList(
            "echo", "exit", "pwd", "cd", "type", "jobs"));

    static class Job {
        int id;
        Process process;
        String command;
        Job(int id, Process process, String command) {
            this.id = id; this.process = process; this.command = command;
        }
    }

    static class RedirectInfo {
        List<String> args = new ArrayList<>();
        String stdoutFile = null;
        boolean appendStdout = false;
        String stderrFile = null;
        boolean appendStderr = false;
    }

    // ─── MAIN LOOP ────────────────────────────────────────────────────────────

    private static boolean rawMode = false;
    private static boolean lastWasTab = false;

    public static void main(String[] args) throws Exception {
        rawMode = enableRawMode();
        if (rawMode) mainLoopRaw(); else mainLoopLine();
    }

    private static boolean enableRawMode() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "stty -icanon -echo min 1 time 0 </dev/tty"});
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    private static void disableRawMode() {
        try { Runtime.getRuntime().exec(new String[]{"sh", "-c", "stty sane </dev/tty"}).waitFor(); }
        catch (Exception ignored) {}
    }

    private static void mainLoopLine() throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        while (true) {
            reapCompletedJobs(true);
            System.out.print("$ "); System.out.flush();
            String input = reader.readLine();
            if (input == null) break;
            input = input.trim();
            if (input.isEmpty()) continue;
            executeInput(input);
        }
    }

    private static void mainLoopRaw() throws Exception {
        StringBuilder line = new StringBuilder();
        try {
            while (true) {
                reapCompletedJobs(true);
                System.out.print("$ "); System.out.flush();
                while (true) {
                    int b = System.in.read();
                    if (b == -1) return;
                    if (b == '\r' || b == '\n') {
                        System.out.println(); System.out.flush(); break;
                    } else if (b == 127 || b == 8) {
                        lastWasTab = false;
                        if (line.length() > 0) {
                            line.deleteCharAt(line.length() - 1);
                            System.out.print("\b \b"); System.out.flush();
                        }
                    } else if (b == 9) {
                        handleTabCompletion(line, lastWasTab);
                        lastWasTab = true;
                        continue;
                    } else if (b == 3) {
                        System.out.println("^C"); System.out.flush();
                        line.setLength(0); break;
                    } else if (b == 4 && line.length() == 0) {
                        return;
                    } else if (b >= 32) {
                        lastWasTab = false;
                        line.append((char) b); System.out.write(b); System.out.flush();
                    }
                }
                String input = line.toString().trim();
                line.setLength(0);
                if (!input.isEmpty()) executeInput(input);
            }
        } finally { disableRawMode(); }
    }

    // ─── TAB COMPLETION ───────────────────────────────────────────────────────

    private static void handleTabCompletion(StringBuilder line, boolean prevWasTab) throws IOException {
        String text = line.toString();
        List<String> tokens = simpleTokenizeForCompletion(text);
        boolean isCommand = tokens.isEmpty() || (!text.endsWith(" ") && tokens.size() == 1);
        String prefix = isCommand
            ? (tokens.isEmpty() ? "" : tokens.get(0))
            : (text.endsWith(" ") ? "" : tokens.get(tokens.size() - 1));
        List<String> completions = isCommand ? getCommandCompletions(prefix) : getFileCompletions(prefix);
        applyCompletion(line, prefix, completions, text, prevWasTab);
    }

    private static void applyCompletion(StringBuilder line, String prefix,
                                        List<String> completions, String originalText,
                                        boolean prevWasTab) throws IOException {
        if (completions.isEmpty()) {
            System.out.write(7); System.out.flush();
        } else if (completions.size() == 1) {
            String toAppend = completions.get(0).substring(prefix.length()) + " ";
            System.out.print(toAppend); System.out.flush();
            line.append(toAppend);
        } else {
            String common = longestCommonPrefix(completions);
            if (common.length() > prefix.length()) {
                // Extend to common prefix
                String toAppend = common.substring(prefix.length());
                System.out.print(toAppend); System.out.flush();
                line.append(toAppend);
            } else {
                // Multiple completions with no unique extension
                if (!prevWasTab) {
                    // First TAB: ring bell
                    System.out.write(7); System.out.flush();
                } else {
                    // Second TAB: show all completions
                    System.out.println();
                    System.out.println(String.join("  ", completions));
                    System.out.print("$ " + originalText);
                    System.out.flush();
                }
            }
        }
    }

    private static List<String> getCommandCompletions(String prefix) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String b : BUILTINS) {
            if (b.startsWith(prefix) && seen.add(b)) result.add(b);
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(":")) {
                File d = new File(dir);
                if (!d.isDirectory()) continue;
                File[] files = d.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.canExecute() && !f.isDirectory()
                        && f.getName().startsWith(prefix) && seen.add(f.getName()))
                        result.add(f.getName());
                }
            }
        }
        Collections.sort(result);
        return result;
    }

    private static List<String> getFileCompletions(String prefix) {
        List<String> result = new ArrayList<>();
        int lastSlash = prefix.lastIndexOf('/');
        String dirPart = lastSlash >= 0 ? prefix.substring(0, lastSlash + 1) : "";
        String namePfx = lastSlash >= 0 ? prefix.substring(lastSlash + 1) : prefix;
        File dir = dirPart.isEmpty() ? currentDirectory
            : (dirPart.startsWith("/") ? new File(dirPart) : new File(currentDirectory, dirPart));
        if (dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.getName().startsWith(namePfx))
                        result.add(dirPart + f.getName() + (f.isDirectory() ? "/" : ""));
                }
            }
        }
        Collections.sort(result);
        return result;
    }

    private static String longestCommonPrefix(List<String> strs) {
        if (strs.isEmpty()) return "";
        String pfx = strs.get(0);
        for (String s : strs) { while (!s.startsWith(pfx)) pfx = pfx.substring(0, pfx.length()-1); }
        return pfx;
    }

    private static List<String> simpleTokenizeForCompletion(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inS = false, inD = false;
        for (char c : text.toCharArray()) {
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (c == ' ' && !inS && !inD) {
                if (cur.length() > 0) { parts.add(cur.toString()); cur.setLength(0); }
            } else cur.append(c);
        }
        if (cur.length() > 0) parts.add(cur.toString());
        return parts;
    }


    // ─── COMMAND DISPATCH ─────────────────────────────────────────────────────

    private static void executeInput(String input) throws Exception {
        List<String> pipeSegments = splitByPipe(input);
        if (pipeSegments.size() > 1) { executePipeline(pipeSegments); return; }

        boolean background = false;
        List<String> rawToks = rawTokenize(input);
        if (!rawToks.isEmpty() && rawToks.get(rawToks.size() - 1).equals("&")) {
            background = true;
            int ampIdx = input.lastIndexOf('&');
            input = input.substring(0, ampIdx).trim();
        }

        RedirectInfo redirect = parseRedirection(input);
        ensureRedirectFiles(redirect);
        List<String> parts = redirect.args;
        if (parts.isEmpty()) return;

        String command = parts.get(0);
        switch (command) {
            case "exit":
                System.exit(parts.size() > 1 ? safeInt(parts.get(1), 0) : 0);
                break;
            case "echo":
                writeOut(String.join(" ", parts.subList(1, parts.size())), redirect);
                break;
            case "pwd":
                writeOut(currentDirectory.getCanonicalPath(), redirect);
                break;
            case "cd": {
                String path = parts.size() > 1 ? parts.get(1) : System.getenv("HOME");
                if (path == null || path.equals("~")) path = System.getenv("HOME");
                File newDir = new File(path);
                if (!newDir.isAbsolute()) newDir = new File(currentDirectory, path);
                newDir = newDir.getCanonicalFile();
                if (newDir.exists() && newDir.isDirectory()) currentDirectory = newDir;
                else System.err.println("cd: " + path + ": No such file or directory");
                break;
            }
            case "type": {
                if (parts.size() < 2) break;
                String cmd = parts.get(1);
                String result;
                if (BUILTINS.contains(cmd)) result = cmd + " is a shell builtin";
                else {
                    File ex = findExecutable(cmd);
                    result = ex != null ? cmd + " is " + ex.getAbsolutePath() : cmd + ": not found";
                }
                writeOut(result, redirect);
                break;
            }
            case "jobs":
                jobsBuiltin(redirect);
                break;
            default:
                runExternal(parts, redirect, background);
        }
    }

    // ─── EXTERNAL COMMAND ─────────────────────────────────────────────────────

    private static void runExternal(List<String> parts, RedirectInfo redirect, boolean background) throws Exception {
        File exec = findExecutable(parts.get(0));
        if (exec == null) { System.err.println(parts.get(0) + ": command not found"); return; }

        ProcessBuilder pb = new ProcessBuilder(parts);
        pb.directory(currentDirectory);
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);

        if (redirect.stdoutFile != null) {
            File f = new File(redirect.stdoutFile);
            pb.redirectOutput(redirect.appendStdout ? ProcessBuilder.Redirect.appendTo(f) : ProcessBuilder.Redirect.to(f));
        } else pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);

        if (redirect.stderrFile != null) {
            File f = new File(redirect.stderrFile);
            pb.redirectError(redirect.appendStderr ? ProcessBuilder.Redirect.appendTo(f) : ProcessBuilder.Redirect.to(f));
        } else pb.redirectError(ProcessBuilder.Redirect.INHERIT);

        Process process = pb.start();
        if (background) {
            String cmdStr = String.join(" ", parts);
            int jobId = nextJobId();
            jobTable.add(new Job(jobId, process, cmdStr));
            System.out.println("[" + jobId + "] " + process.pid());
        } else {
            process.waitFor();
        }
    }

    // ─── PIPELINE ─────────────────────────────────────────────────────────────

    private static void executePipeline(List<String> segments) throws Exception {
        List<RedirectInfo> redirects = new ArrayList<>();
        List<List<String>> allParts = new ArrayList<>();
        for (String seg : segments) {
            RedirectInfo r = parseRedirection(seg.trim());
            redirects.add(r);
            allParts.add(r.args);
        }

        boolean hasBuiltin = allParts.stream().anyMatch(p -> !p.isEmpty() && BUILTINS.contains(p.get(0)));
        if (!hasBuiltin) {
            List<ProcessBuilder> pbs = new ArrayList<>();
            for (int i = 0; i < allParts.size(); i++) {
                List<String> parts = allParts.get(i);
                if (parts.isEmpty()) continue;
                ProcessBuilder pb = new ProcessBuilder(parts);
                pb.directory(currentDirectory);
                pb.redirectError(ProcessBuilder.Redirect.INHERIT);
                if (i == 0) pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
                if (i == allParts.size() - 1) {
                    RedirectInfo last = redirects.get(i);
                    if (last.stdoutFile != null) {
                        File f = new File(last.stdoutFile);
                        pb.redirectOutput(last.appendStdout ? ProcessBuilder.Redirect.appendTo(f) : ProcessBuilder.Redirect.to(f));
                    } else pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
                }
                pbs.add(pb);
            }
            List<Process> procs = ProcessBuilder.startPipeline(pbs);
            if (!procs.isEmpty()) procs.get(procs.size() - 1).waitFor();
        } else {
            executeMixedPipeline(allParts, redirects);
        }
    }

    private static void executeMixedPipeline(List<List<String>> allParts, List<RedirectInfo> redirects) throws Exception {
        int n = allParts.size();
        PipedOutputStream[] pipeOuts = new PipedOutputStream[n - 1];
        PipedInputStream[] pipeIns = new PipedInputStream[n - 1];
        for (int i = 0; i < n - 1; i++) {
            pipeOuts[i] = new PipedOutputStream();
            pipeIns[i] = new PipedInputStream(pipeOuts[i], 65536);
        }

        List<Thread> threads = new ArrayList<>();
        List<Process> processes = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            List<String> parts = allParts.get(i);
            if (parts.isEmpty()) continue;
            String cmd = parts.get(0);
            final int idx = i;
            final InputStream stdinSrc = (i == 0) ? null : pipeIns[i - 1];
            final OutputStream stdoutDst = (i == n - 1) ? null : pipeOuts[i];
            final RedirectInfo redir = redirects.get(i);
            final List<String> finalParts = parts;

            if (BUILTINS.contains(cmd)) {
                Thread t = new Thread(() -> {
                    try {
                        PrintStream out;
                        if (stdoutDst != null) out = new PrintStream(stdoutDst, true);
                        else if (redir.stdoutFile != null) out = new PrintStream(new FileOutputStream(redir.stdoutFile, redir.appendStdout), true);
                        else out = System.out;
                        runBuiltinPipeline(finalParts, stdinSrc, out);
                        if (stdoutDst != null) { out.flush(); stdoutDst.close(); }
                        else if (redir.stdoutFile != null) out.close();
                    } catch (Exception e) { /* ignore */ }
                });
                t.setDaemon(true); t.start(); threads.add(t);
            } else {
                File exec = findExecutable(cmd);
                if (exec == null) { System.err.println(cmd + ": command not found"); continue; }
                ProcessBuilder pb = new ProcessBuilder(parts);
                pb.directory(currentDirectory);
                pb.redirectError(ProcessBuilder.Redirect.INHERIT);
                pb.redirectInput(stdinSrc != null ? ProcessBuilder.Redirect.PIPE : ProcessBuilder.Redirect.INHERIT);
                if (stdoutDst != null) pb.redirectOutput(ProcessBuilder.Redirect.PIPE);
                else if (redir.stdoutFile != null) {
                    File f = new File(redir.stdoutFile);
                    pb.redirectOutput(redir.appendStdout ? ProcessBuilder.Redirect.appendTo(f) : ProcessBuilder.Redirect.to(f));
                } else pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);

                Process process = pb.start();
                processes.add(process);

                if (stdinSrc != null) {
                    final InputStream fin = stdinSrc;
                    final OutputStream pin = process.getOutputStream();
                    Thread p = new Thread(() -> { try { pumpStream(fin, pin); } catch (Exception e) {} });
                    p.setDaemon(true); p.start(); threads.add(p);
                }
                if (stdoutDst != null) {
                    final InputStream pout = process.getInputStream();
                    final OutputStream fdst = stdoutDst;
                    Thread p = new Thread(() -> { try { pumpStream(pout, fdst); } catch (Exception e) {} });
                    p.setDaemon(true); p.start(); threads.add(p);
                }
            }
        }
        for (Process p : processes) p.waitFor();
        for (Thread t : threads) t.join(5000);
    }

    private static void pumpStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[4096]; int len;
        try { while ((len = in.read(buf)) != -1) out.write(buf, 0, len); }
        finally { try { out.close(); } catch (Exception e) {} }
    }

    private static void runBuiltinPipeline(List<String> parts, InputStream stdinSrc, PrintStream out) throws Exception {
        switch (parts.get(0)) {
            case "echo": out.println(String.join(" ", parts.subList(1, parts.size()))); break;
            case "pwd":  out.println(currentDirectory.getCanonicalPath()); break;
            case "type":
                if (parts.size() < 2) break;
                String t = parts.get(1);
                if (BUILTINS.contains(t)) out.println(t + " is a shell builtin");
                else { File ex = findExecutable(t); out.println(ex != null ? t + " is " + ex.getAbsolutePath() : t + ": not found"); }
                break;
            case "jobs":
                for (Job job : jobTable) out.println("[" + job.id + "]" + jobMarker(job) + "  " + padStatus("Running") + job.command + " &");
                break;
        }
    }

    // ─── JOB TABLE ────────────────────────────────────────────────────────────

    private static int nextJobId() {
        Set<Integer> used = new HashSet<>();
        for (Job j : jobTable) used.add(j.id);
        int id = 1;
        while (used.contains(id)) id++;
        return id;
    }

    private static void reapCompletedJobs(boolean printDone) {
        List<Job> reaped = new ArrayList<>();
        for (Job job : jobTable) if (!job.process.isAlive()) reaped.add(job);
        for (Job job : reaped) {
            if (printDone) System.out.println("[" + job.id + "]" + jobMarker(job) + "  " + padStatus("Done") + job.command);
            jobTable.remove(job);
        }
    }

    /** Show all jobs: Done (and reap) then Running */
    private static void jobsBuiltin(RedirectInfo redirect) throws IOException {
        StringBuilder sb = new StringBuilder();
        List<Job> toRemove = new ArrayList<>();
        // Snapshot markers before removing anything
        for (Job job : new ArrayList<>(jobTable)) {
            String marker = jobMarker(job);
            if (!job.process.isAlive()) {
                sb.append("[").append(job.id).append("]").append(marker)
                  .append("  ").append(padStatus("Done")).append(job.command).append("\n");
                toRemove.add(job);
            } else {
                sb.append("[").append(job.id).append("]").append(marker)
                  .append("  ").append(padStatus("Running")).append(job.command).append(" &\n");
            }
        }
        jobTable.removeAll(toRemove);
        if (redirect.stdoutFile != null) writeToFile(redirect.stdoutFile, sb.toString(), redirect.appendStdout);
        else System.out.print(sb.toString());
    }

    private static String jobMarker(Job job) {
        if (jobTable.isEmpty()) return "+";
        Job mostRecent = jobTable.get(jobTable.size() - 1);
        if (job.id == mostRecent.id) return "+";
        if (jobTable.size() >= 2) { Job second = jobTable.get(jobTable.size() - 2); if (job.id == second.id) return "-"; }
        return " ";
    }

    private static String padStatus(String status) { return String.format("%-24s", status); }

    // ─── OUTPUT HELPERS ───────────────────────────────────────────────────────

    private static void writeOut(String text, RedirectInfo redirect) throws IOException {
        if (redirect.stdoutFile != null) writeToFile(redirect.stdoutFile, text + "\n", redirect.appendStdout);
        else System.out.println(text);
    }

    private static void writeToFile(String filename, String content, boolean append) throws IOException {
        try (FileWriter fw = new FileWriter(filename, append)) { fw.write(content); }
    }

    // ─── PARSING ──────────────────────────────────────────────────────────────

    private static RedirectInfo parseRedirection(String input) {
        List<String> rawToks = rawTokenize(input);
        RedirectInfo info = new RedirectInfo();
        List<String> cleanToks = new ArrayList<>();
        int i = 0;
        while (i < rawToks.size()) {
            String tok = rawToks.get(i);
            if ((tok.equals(">") || tok.equals("1>")) && i + 1 < rawToks.size()) {
                info.stdoutFile = unquote(rawToks.get(++i)); info.appendStdout = false;
            } else if ((tok.equals(">>") || tok.equals("1>>")) && i + 1 < rawToks.size()) {
                info.stdoutFile = unquote(rawToks.get(++i)); info.appendStdout = true;
            } else if (tok.equals("2>") && i + 1 < rawToks.size()) {
                info.stderrFile = unquote(rawToks.get(++i)); info.appendStderr = false;
            } else if (tok.equals("2>>") && i + 1 < rawToks.size()) {
                info.stderrFile = unquote(rawToks.get(++i)); info.appendStderr = true;
            } else cleanToks.add(tok);
            i++;
        }
        info.args = parseArgs(String.join(" ", cleanToks));
        return info;
    }

    private static List<String> rawTokenize(String input) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inS = false, inD = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\'' && !inD) { inS = !inS; cur.append(c); }
            else if (c == '"' && !inS) { inD = !inD; cur.append(c); }
            else if (c == '\\' && !inS && !inD && i + 1 < input.length()) { cur.append(c); cur.append(input.charAt(++i)); }
            else if (Character.isWhitespace(c) && !inS && !inD) { if (cur.length() > 0) { tokens.add(cur.toString()); cur.setLength(0); } }
            else cur.append(c);
        }
        if (cur.length() > 0) tokens.add(cur.toString());
        return tokens;
    }

    private static String unquote(String raw) {
        List<String> r = parseArgs(raw);
        return r.isEmpty() ? raw : r.get(0);
    }

    private static List<String> parseArgs(String input) {
        List<String> args = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inS = false, inD = false, hasContent = false;

        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);

            if (inS) {
                if (c == '\'') inS = false;
                else cur.append(c);
                continue;
            }
            if (inD) {
                if (c == '"') inD = false;
                else if (c == '\\' && i + 1 < input.length()) {
                    char n = input.charAt(i + 1);
                    if (n == '"' || n == '\\') { cur.append(n); i++; }
                    else { cur.append('\\'); cur.append(n); i++; }
                } else cur.append(c);
                continue;
            }
            // outside quotes
            if (c == '\\' && i + 1 < input.length()) { cur.append(input.charAt(++i)); hasContent = true; continue; }
            if (c == '\'') { inS = true; hasContent = true; continue; }
            if (c == '"') { inD = true; hasContent = true; continue; }
            if (Character.isWhitespace(c)) {
                if (cur.length() > 0 || hasContent) { args.add(cur.toString()); cur.setLength(0); hasContent = false; }
                continue;
            }
            cur.append(c); hasContent = true;
        }
        if (cur.length() > 0 || hasContent) args.add(cur.toString());
        return args;
    }

    private static List<String> splitByPipe(String input) {
        List<String> segs = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inS = false, inD = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\'' && !inD) { inS = !inS; cur.append(c); }
            else if (c == '"' && !inS) { inD = !inD; cur.append(c); }
            else if (c == '|' && !inS && !inD) { segs.add(cur.toString()); cur.setLength(0); }
            else cur.append(c);
        }
        segs.add(cur.toString());
        return segs;
    }

    // ─── UTILITIES ────────────────────────────────────────────────────────────

    private static void ensureRedirectFiles(RedirectInfo redirect) throws IOException {
        if (redirect.stdoutFile != null && !redirect.appendStdout) {
            new FileOutputStream(redirect.stdoutFile, false).close();
        }
        if (redirect.stderrFile != null && !redirect.appendStderr) {
            new FileOutputStream(redirect.stderrFile, false).close();
        }
        // For append mode, ensure the file exists (but don't truncate)
        if (redirect.stdoutFile != null && redirect.appendStdout) {
            new FileOutputStream(redirect.stdoutFile, true).close();
        }
        if (redirect.stderrFile != null && redirect.appendStderr) {
            new FileOutputStream(redirect.stderrFile, true).close();
        }
    }

    private static File findExecutable(String cmd) {
        if (cmd.contains("/")) {
            File f = new File(cmd);
            if (!f.isAbsolute()) f = new File(currentDirectory, cmd);
            try { f = f.getCanonicalFile(); } catch (IOException e) {}
            return (f.exists() && f.canExecute()) ? f : null;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        for (String dir : pathEnv.split(File.pathSeparator)) {
            File f = new File(dir, cmd);
            if (f.exists() && f.canExecute()) return f;
        }
        return null;
    }

    private static int safeInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }
}

