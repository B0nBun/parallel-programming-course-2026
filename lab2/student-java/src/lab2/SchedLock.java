package lab2;

/* Этап 2: лок, о котором знает планировщик. Поток, ждущий занятый лок, не попадает в enabled;
 * обычный synchronized / ReentrantLock здесь нельзя — поток уснёт с ходом в руках и всё зависнет.
 * Лог: "lock <имя>", "unlock <имя>". Планировщик должен знать все локи, чтобы печатать held={a:A, b:B}. */
public final class SchedLock {
    final String name;
    final Scheduler scheduler;
    volatile Scheduler.Handle owner;

    public SchedLock(Scheduler scheduler, String name) {
        this.scheduler = scheduler;
        this.name = name;
        this.scheduler.locks.add(this);
    }

    public void lock() {
        scheduler.lockImpl(this);
    }

    public void unlock() {
        scheduler.unlockImpl(this);
    }
}
