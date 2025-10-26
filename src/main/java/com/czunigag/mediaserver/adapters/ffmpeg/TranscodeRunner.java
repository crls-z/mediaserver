package com.czunigag.mediaserver.adapters.ffmpeg;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;

public class TranscodeRunner {
    public Process start(java.util.List<String> args, Path cwd) throws Exception {
        return new ProcessBuilder(args).redirectErrorStream(true).directory(cwd.toFile()).start();
    }

    public LogTail attachLogger(Process p, long mediaId) {
        var tail = new LogTail(400);
        new Thread(() -> {
            try (var r = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line; while ((line = r.readLine()) != null) {
                    tail.add(line); System.out.println("[ffmpeg]["+mediaId+"] "+line);
                }
            } catch (Exception ignore) {}
        },"ffmpeg-log-"+mediaId).start();
        
        return tail;
    }

    public boolean awaitFirstVariant(Path v0, Path v1, Duration timeout, Process p, LogTail tail) {
        long hard = timeout.toNanos(), last = System.nanoTime(); long lastCnt = -1;
        while (true) {
            if (existsNonEmpty(v0) || existsNonEmpty(v1)) return true;
            long cnt = countSegs(v0.getParent()) + countSegs(v1.getParent());
            if (cnt != lastCnt) { 
                lastCnt = cnt; last = System.nanoTime(); 
            }
            try { 
                int ex = p.exitValue(); System.err.println("[ffmpeg] early exit "+ex+"\n"+tail.tail()); return false; 
            }
            catch (IllegalThreadStateException ignore) {}
            if (System.nanoTime() - last > hard) return false;
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
        }
    }

    public void spawnWaiter(long id, Process p, java.util.concurrent.ConcurrentHashMap<Long,Process> running) {
        new Thread(() -> {
            try { 
                System.out.println("[ffmpeg]["+id+"] exited "+p.waitFor());
            }
            catch (InterruptedException ie) { 
                Thread.currentThread().interrupt(); 
            }
            finally { 
                running.remove(id); 
            }
        },"ffmpeg-wait-"+id).start();
    }

    public void safeDestroy(Process p){ try{p.destroy();}catch(Exception ignore){} try{p.destroyForcibly();}catch(Exception ignore){} }

    private long countSegs(Path dir){
        if (dir==null || !Files.isDirectory(dir)) return 0;
        try (var s = Files.list(dir)) {
            return s.filter(p -> { String n=p.getFileName().toString(); return n.startsWith("seg")&&n.endsWith(".ts"); }).count();
        } catch (Exception e) { 
            return 0; 
        }
    }
    private boolean existsNonEmpty(Path p){ 
        try { 
            return Files.exists(p) && Files.size(p)>0; 
        } catch(Exception e){ 
            return false; 
        } 
    }

    public static final class LogTail {
        private final int cap; private final ArrayDeque<String> q=new ArrayDeque<>();
        public LogTail(int cap){ this.cap=cap; }
        public synchronized void add(String s){ q.addLast(s); if(q.size()>cap) q.removeFirst(); }
        public synchronized String tail(){ var sb=new StringBuilder(); for(String s:q) sb.append(s).append('\n'); return sb.toString(); }
    }
}
