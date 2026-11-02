package lab2;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.random.RandomGenerator;

/* Стратегии выбора следующего потока.
 * FirstAlive — этап 1, Replay — этап 2, RandomPick — этап 3, Dfs — этап 4 (ограничение bound — этап 5).
 * enabled — номера потоков, которые могут сделать шаг, по возрастанию; last — прошлый выбранный (-1 в начале). */
public final class Strategies {
    private Strategies() { }

    /** Всегда первый поток из enabled. */
    public static final class FirstAlive implements Strategy {
        public int pick(List<Integer> enabled, int last) {
            return enabled.get(0);
        }
    }

    /** Проигрывает трассу: на i-м решении выбирает поток trace[i] ('A' -> 0, 'B' -> 1). */
    public static final class Replay implements Strategy {
        final String trace;
        int i = 0;

        public Replay(String trace) {
            this.trace = trace;
        }

        /** Сбросить позицию в трассе перед прогоном. */
        public void beginRun() {
            i = 0;
        }

        public int pick(List<Integer> enabled, int last) {
            if (i >= trace.length())
                throw new RuntimeException("Replay: трасса закончилась, а решения ещё нужны (" + trace + ")");
            int want = trace.charAt(i++) - 'A';        // 'A' -> 0, 'B' -> 1, ...
            for (int idx : enabled)
                if (idx == want) return idx;
            throw new RuntimeException("Replay: поток '" + trace.charAt(i - 1)
                    + "' не в enabled — трасса нарушает ограничения (" + trace + ")");
        }
    }

    /** Случайный поток: enabled.get(rnd.nextInt(enabled.size())), rnd = new java.util.Random(seed). */
    public static final class RandomPick implements Strategy {
        RandomGenerator random;

        public RandomPick(long seed) {
            this.random = new Random(seed);
        }

        public int pick(List<Integer> enabled, int last) {
            return enabled.get(this.random.nextInt(enabled.size()));
        }
    }

    /** Stateless DFS по дереву выборов: каждый прогон с нуля, повторяет префикс прошлого и берёт следующий вариант.
     *  bound — максимум вытеснений (этап 5); для dfs runner передаёт Integer.MAX_VALUE. */
    public static final class Dfs implements Strategy {
        final int bound;
        final ArrayList<Integer> prevPath = new ArrayList<>();
        int diviationIdx = -1;
        int nextProbeIdx = -1;
        int pickIdx = 0;
        int preemptions = 0;

        public Dfs(int bound) {
            this.bound = bound;
        }

        /** Подготовиться к новому прогону (позиция в пути, счётчик вытеснений). */
        public void beginRun() {
            pickIdx = 0;
            nextProbeIdx = -1;
            preemptions = 0;
        }

        public int pick(List<Integer> enabled, int last) {
            assert !enabled.isEmpty();
            int choice;
            if (this.diviationIdx == this.pickIdx) {
                choice = this.prevPath.get(this.pickIdx) + 1;
            } else if (this.pickIdx < this.diviationIdx) {
                choice = this.prevPath.get(this.pickIdx);
            } else {
                choice = 0;
            }

            boolean budgetExhausted = this.preemptions >= this.bound;
            boolean lastAlive = last != -1 && enabled.contains(last);
            boolean canSwitch = !budgetExhausted || !lastAlive;
            if (!canSwitch) {
                choice = enabled.indexOf(last);
            }

            while (this.prevPath.size() <= this.pickIdx) {
                this.prevPath.add(-1);
            }

            this.prevPath.set(this.pickIdx, choice);
            if (canSwitch && choice + 1 < enabled.size()) {
                this.nextProbeIdx = this.pickIdx;
            }

            if (lastAlive && enabled.get(choice) != last) {
                this.preemptions++;
            }
            this.pickIdx++;
            return enabled.get(choice);
        }

        /** Выбрать следующий путь; false — дерево обойдено. */
        public boolean endRun() {
            this.diviationIdx = this.nextProbeIdx;
            return this.diviationIdx != -1;
        }
    }
}
