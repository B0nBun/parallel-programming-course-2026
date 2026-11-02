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

    /** Имена потоков */
    final Map<Long, String> tnames = new HashMap<>();
    /** Handle текущего потока */
    private static final ThreadLocal<Handle> CURRENT = new ThreadLocal<>();
    /** Зарегистрированные потоки в порядке spawn. */
    private final List<Handle> threads = new ArrayList<>();
    /** Семафор планировщика: поток сигналит о своём ходе, планировщик ждёт на нём. */
    private final Semaphore sched = new Semaphore(0);
    /** Зарегистрированные локи (в порядке создания): нужны для held={…}. */
    final List<SchedLock> locks = new ArrayList<>();
    /** Прогон прерван deadlock'ом: раскручивающиеся потоки молчат и выходят. */
    private boolean aborted = false;
    /** Трасса выбранных потоков. */
    private final StringBuilder trace = new StringBuilder();

    public Scheduler() { }

    /** Зарегистрировать поток. Потоки получают буквы A, B, C… в порядке вызова spawn. */
    public void spawn(Runnable body) {
        Handle h = new Handle(body, this);
        h.name = threadName(h.thread.threadId());
        threads.add(h);
    }

    /** Запустить потоки и вести их по одному: на каждой паузе спросить strategy.pick(enabled, last). */
    public void run(Strategy strategy) {
        strategy.beginRun();
        for (Handle h : threads) h.thread.start();

        // Довести каждый поток до первой паузы (перед его первой операцией с общими данными).
        for (Handle h : threads) { h.go.release(); acquire(sched); }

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
            try { h.thread.join(); } catch (InterruptedException e) { throw new RuntimeException(e); }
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
            // Условие сейчас ложно: поток ждёт и не участвует в выборе (этап 6).
            do {
                if (h.scheduler.aborted) throw new DeadlockAbort();
                h.awaitCond = cond;
                h.yield(Handle.Phase.BLOCK_AWAIT);
            } while (!cond.getAsBoolean());
            h.awaitCond = null;
        } else {
            // Условие уже истинно: как перед обращением к общему состоянию.
            pauseBeforeShared();
        }
        // Как point(): await пишет await done и требует паузу перед следующей операцией.
        h.touched = true;
        Scheduler.logOp("await done");
    }

    /** Пауза перед обращением к общим данным (Shared): отдать ход, если с прошлой паузы трогалось общее. */
    static void pauseBeforeShared() {
        Handle h = CURRENT.get();
        if (h == null) return;
        if (h.scheduler.aborted) throw new DeadlockAbort();
        if (h.touched) h.yield(Handle.Phase.CANDIDATE);
        h.touched = true;
    }

    /** Записать строку операции в лог, если логирование включено. */
    static void logOp(String op) {
        Handle h = CURRENT.get();
        if (h != null && h.scheduler.logging && !h.scheduler.aborted) {
            h.scheduler.log.add(h.name + "  " + op);
        }
    }

    /** Взять лок: пауза-развилка; если занят — ждать, не участвуя в выборе. */
    void lockImpl(SchedLock lock) {
        if (aborted) throw new DeadlockAbort();
        Handle h = CURRENT.get();
        h.touched = true;
        h.wantsLock = lock;
        h.yield(Handle.Phase.BLOCK_LOCK);        // обязательная пауза перед обращением к локу
        for (;;) {
            if (aborted) throw new DeadlockAbort();
            if (lock.owner == null || lock.owner == h) {
                lock.owner = h;
                h.wantsLock = null;
                logOp("lock " + lock.name);
                return;
            }
            h.wantsLock = lock;                  // лок занят — снова спим, пока не освободится
            h.yield(Handle.Phase.BLOCK_LOCK);
        }
    }

    /** Освободить лок: пауза, снять владельца, разбудить ждавшие потоки. */
    void unlockImpl(SchedLock lock) {
        if (aborted) return;             // при раскрутке после deadlock — тихо
        pauseBeforeShared();
        Handle h = CURRENT.get();
        if (lock.owner == h) lock.owner = null;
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

    /** Ручка одного потока. */
    final static class Handle {
        /** Фаза жизненного цикла потока (одна из взаимоисключающих). */
        static enum Phase {
            RUNNING,         // исполняется (не на паузе)
            CANDIDATE,       // на паузе, свободен — кандидат на выбор
            BLOCK_AWAIT,     // ждёт условие await — не кандидат
            BLOCK_LOCK,      // ждёт лок (wantsLock) — кандидат, только если лок свободен
            FINISHED         // закончил работу
        }

        final Scheduler scheduler;
        String name;
        final Thread thread;
        final Semaphore go = new Semaphore(0);

        volatile Phase phase = Phase.RUNNING;
        volatile SchedLock wantsLock;   // осмыслен только при phase==BLOCK_LOCK
        volatile BooleanSupplier awaitCond; // условие await, проверяется в enabledNow (этап 6)
        boolean touched = true;         // трогал ли общее с прошлой паузы (true — первая операция становится паузой)

        boolean alive() { return phase != Phase.FINISHED; }

        /** Может ли поток прямо сейчас быть выбран? */
        boolean enabledNow() {
            switch (phase) {
                case CANDIDATE:  return true;
                case BLOCK_LOCK: return wantsLock == null
                                    || wantsLock.owner == null
                                    || wantsLock.owner == this;
                case BLOCK_AWAIT: return awaitCond != null && awaitCond.getAsBoolean(); // условие выполнилось — можно будить
                default:         return false;  // RUNNING, FINISHED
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
                    // глушим: поток раскручен после deadlock
                } finally {
                    phase = Phase.FINISHED;
                    scheduler.sched.release();
                }
            }, "thread");
        }

        /** Отдать ход планировщику в фазе p и уснуть до следующего выбора. */
        void yield(Phase p) {
            phase = p;
            scheduler.sched.release();
            acquire(go);
            phase = Phase.RUNNING;
        }
    }
}
