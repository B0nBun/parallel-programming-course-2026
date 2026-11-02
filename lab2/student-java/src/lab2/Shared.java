package lab2;

/* Этап 1: общая переменная. Перед каждым get/set — точка переключения (пауза планировщика),
 * после — строка в лог: чтение "<имя> -> <значение>", запись "<имя> = <значение>".
 * getAcquire/setRelease для планировщика ведут себя так же, как get/set. */
public final class Shared<T> {
    private final String name;
    private T value;

    public Shared(String name, T value) {
        this.name = name;
        this.value = value;
    }

    public T get() {
        Scheduler.pauseBeforeShared();
        T v = value;
        Scheduler.logOp(name + " -> " + v);
        return v;
    }

    public void set(T v) {
        Scheduler.pauseBeforeShared();
        value = v;
        Scheduler.logOp(name + " = " + v);
    }

    public T getAcquire() {
        return this.get();
    }

    public void setRelease(T v) {
        this.set(v);
    }

    public T peek() {
        return value;
    }
}
