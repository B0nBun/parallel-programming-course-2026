package lab2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/* Этап 1: планировщик, который ведёт настоящие потоки строго по одному (передача хода через семафоры).
 * Этап 2: обнаружение deadlock в главном цикле и корректное завершение застрявших потоков.
 * Внутреннее устройство (свои классы, семафоры, вспомогательные методы для Shared и SchedLock) придумываете сами. */
public final class Scheduler {
    /** Если true, каждая операция с общими данными добавляет строку в log. Выставляет runner. */
    boolean logging;
    /** Лог прогона: строки "<поток>  <операция>", например "A  lock mu", "A  balance -> 100". */
    final List<String> log = new ArrayList<>();
    /** null, если deadlock не было; иначе "held={a:A, b:B}" (этап 2). */
    String deadlock;

    final Map<Long, String> tnames = new HashMap<>();
    private static final ThreadLocal<Handle> CURRENT = new ThreadLocal<>();
    /** Зарегистрированные потоки в порядке spawn. */
    private final List<Handle> threads = new ArrayList<>();

    private final Semaphore sched = new Semaphore(0);
    final List<SchedLock> locks = new ArrayList<>();
    /** Прогон прерван deadlock'ом */
    private boolean aborted = false;

    private final StringBuilder trace = new StringBuilder();

    public Scheduler() {}

    /** Зарегистрировать поток. Потоки получают буквы A, B, C… в порядке вызова spawn. */
    public void spawn(Runnable body) {
        Handle h = new Handle(body, this);
        h.name = threadName(h.thread.threadId());
        threads.add(h);
    }

    /** Запустить потоки и вести их по одному: на каждой паузе спросить strategy.pick(enabled, last). */
    public void run(Strategy strategy) {
        strategy.beginRun();
        for (Handle h : threads) {
            h.thread.start();
        }

        for (Handle h : threads) {
            h.go.release();
            acquire(sched);
        }

        int last = -1;
        while (true) {
            List<Integer> enabled = new ArrayList<>();
            boolean anyAlive = false;

            for (int i = 0; i < threads.size(); i++) {
                Handle h = threads.get(i);
                if (h.alive()) anyAlive = true;
                if (h.enabledNow()) enabled.add(i);
            }

            if (enabled.isEmpty()) {
                if (anyAlive) {
                    deadlock = computeHeld();
                    aborted = true;
                    for (Handle h : threads) if (h.alive()) h.go.release();
                }
                break;
            }

            int chosen = strategy.pick(enabled, last);
            last = chosen;
            trace.append(threads.get(chosen).name);

            threads.get(chosen).go.release();
            acquire(sched);
        }

        for (Handle h : threads) {
            try {
                h.thread.join();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /** Трасса прогона: буквы потоков, выбранных во всех решениях подряд, например "AAAABB". */
    public String traceString() {
        return trace.toString();
    }

    /** window() из тестовых программ: пауза перед следующей операцией с общими данными обязательна. */
    public static void point() {
        Handle h = CURRENT.get();
        if (h == null) return;
        h.touched = true;
        Scheduler.logOp("window");
    }

    /** Ждать, пока cond не станет true. До этого поток не попадает в enabled. */
    public static void await(BooleanSupplier cond) {
        Handle h = CURRENT.get();
        if (h == null) return;
        if (!cond.getAsBoolean()) {
            // Условие сейчас ложно - поток ждёт и не участвует в выборе.
            do {
                if (h.scheduler.aborted) throw new DeadlockAbort();
                h.awaitCond = cond;
                h.yield(Handle.Phase.BLOCK_AWAIT);
            } while (!cond.getAsBoolean());
            h.awaitCond = null;
        } else {
            // Условие уже истинно - как перед обращением к общему состоянию.
            pauseBeforeShared();
        }
        h.touched = true;
        Scheduler.logOp("await done");
    }

    static void pauseBeforeShared() {
        Handle h = CURRENT.get();
        if (h == null) return;
        if (h.scheduler.aborted) throw new DeadlockAbort();
        if (h.touched) h.yield(Handle.Phase.CANDIDATE);

        h.touched = true;
    }

    static void logOp(String op) {
        Handle h = CURRENT.get();
        if (h == null) return;
        if (!h.scheduler.logging) return;
        if (h.scheduler.aborted) return;

        h.scheduler.log.add(h.name + "  " + op);
    }

    void lockImpl(SchedLock lock) {
        if (aborted) throw new DeadlockAbort();
        Handle h = CURRENT.get();
        h.touched = true;
        h.wantsLock = lock;
        h.yield(Handle.Phase.BLOCK_LOCK);
        while (true) {
            if (aborted) throw new DeadlockAbort();
            if (lock.owner == null || lock.owner == h) {
                lock.owner = h;
                h.wantsLock = null;
                logOp("lock " + lock.name);
                return;
            }
            h.wantsLock = lock;                
            h.yield(Handle.Phase.BLOCK_LOCK);
        }
    }

    /** Освободить лок: пауза, снять владельца, разбудить ждавшие потоки. */
    void unlockImpl(SchedLock lock) {
        if (aborted) return;             // при раскрутке после deadlock — тихо
        pauseBeforeShared();
        Handle h = CURRENT.get();
        if (lock.owner == h) {
            lock.owner = null;
        }
        logOp("unlock " + lock.name);
    }

    private String threadName(long threadId) {
        return this.tnames.computeIfAbsent(threadId, (id) -> {
            int size = this.tnames.size();
            char name = (char) ((int) 'A' + size);
            return String.valueOf(name);
        });
    }

    private String computeHeld() {
        StringBuilder sb = new StringBuilder("held={");
        boolean first = true;
        for (SchedLock l : locks) {
            if (l.owner != null) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(l.name).append(':').append(l.owner.name);
            }
        }
        return sb.append('}').toString();
    }

    private static void acquire(Semaphore sem) {
        try {
            sem.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static final class DeadlockAbort extends RuntimeException {}

    final static class Handle {
        static enum Phase {
            RUNNING,     // исполняетс
            CANDIDATE,   // на паузе, кандидат на выбор
            BLOCK_AWAIT, // ждёт условие await
            BLOCK_LOCK,  // ждёт лок, кандидат если лок свободен
            FINISHED     // закончил работу
        }

        final Scheduler scheduler;
        String name;
        final Thread thread;
        final Semaphore go = new Semaphore(0);

        volatile Phase phase = Phase.RUNNING;
        volatile SchedLock wantsLock;       // phase == BLOCK_LOCK
        volatile BooleanSupplier awaitCond; // phase == BLOCK_AWAIT
        boolean touched = true;             // трогал ли поток общие данные с прошлой паузы

        boolean alive() { return phase != Phase.FINISHED; }

        boolean enabledNow() {
            switch (phase) {
                case CANDIDATE:   return true;
                case BLOCK_LOCK:  return wantsLock == null
                                    || wantsLock.owner == null
                                    || wantsLock.owner == this;
                case BLOCK_AWAIT: return awaitCond != null && awaitCond.getAsBoolean();
                default:          return false;  // RUNNING, FINISHED
            }
        }

        Handle(Runnable body, Scheduler scheduler) {
            this.scheduler = scheduler;
            this.thread = new Thread(() -> {
                CURRENT.set(this);
                acquire(go);
                try {
                    body.run();
                } catch (DeadlockAbort e) {
                    // ...
                } finally {
                    phase = Phase.FINISHED;
                    scheduler.sched.release();
                }
            }, "thread");
        }

        void yield(Phase p) {
            phase = p;
            scheduler.sched.release();
            acquire(go);
            phase = Phase.RUNNING;
        }
    }
}
