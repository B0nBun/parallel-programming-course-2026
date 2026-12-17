import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class StudentWorker {
    static int partition(String category, int partitions) {
        return Math.abs(category.hashCode()) % partitions;
    }

    static void map(Broker.Chunk chunk, int partitions, int level, Broker broker) throws Exception {
        Map<String, Long> results = new HashMap<>();
        
        for (String row : chunk.rows()) {
            Row parsed;
            try {
                parsed = Row.parse(row);
            } catch (IllegalArgumentException | NullPointerException e) { // level 3: dlq handling
                broker.dlq(row);
                continue;
            }
            if (parsed.status() != Status.PAID) {
                continue;
            }

            if (level == 1) {
                broker.append(
                    StudentWorker.partition(parsed.category(), partitions),
                    parsed.id(),
                    parsed.category(),
                    parsed.value()
                );
            } else {
                results.compute(
                    parsed.category(),
                    (_c, x) -> Objects.requireNonNullElse(x, 0l) + parsed.value()
                );
            }
        }
        if (level > 1) {
            for (var entry : results.entrySet()) {
                broker.append(
                    StudentWorker.partition(entry.getKey(), partitions),
                    chunk.id() + ":" + entry.getKey(),
                    entry.getKey(),
                    entry.getValue()
                );
            }
        }
        broker.ack(chunk.tag());
    }

    static void reduce(int partition, int level, Broker broker) throws Exception {
        final int maxRecords = 100;

        Map<String, Long> results = new HashMap<>();
        Set<String> accountedRecordKeys = new HashSet<>();

        while (true) {
            Broker.Batch batch = null;
            while (true) {
                batch = broker.read(partition, broker.offset(partition), maxRecords);
                if (batch.state() != Broker.State.WAIT) {
                    break;
                }
                Thread.sleep(5); // arbitrary sleep
            }

            if (batch.state() == Broker.State.EOF) {
                break;
            }

            int maxOffset = 0;
            for (Broker.Record record : batch.records()) {
                maxOffset = Math.max(maxOffset, record.offset());
                boolean didNotContain = accountedRecordKeys.add(record.key());
                if (didNotContain) { // level 4: no double-counting same keys
                    results.compute(
                        record.category(),
                        (_c, x) -> Objects.requireNonNullElse(x, 0l) + record.value()
                    );           
                }
            }
            // TODO: Maybe should call after each record
            broker.commit(partition, maxOffset + 1);
        }

        for (var entry : results.entrySet()) {
            broker.result(partition, entry.getKey(), entry.getValue());
        }
    }

    private static record Row(String id, String category, Long value, Status status) {
        private static Row parse(String row) {
            var s = new String[4];
            for (int i = 0; i < s.length; i ++) {
                int idx = row.indexOf(',');
                String part = idx != -1 ? row.substring(0, idx) : row;
                s[i] = part;
                row = row.substring(idx + 1);
            }
            if (s[0].trim() == "") {
                throw new IllegalArgumentException("empty order id");
            }
            if (s[1].trim() == "") {
                throw new IllegalArgumentException("empty category");
            }
            long value = Long.parseLong(s[2]);
            if (value < 0) {
                throw new IllegalArgumentException("negative value");
            }
            return new Row(s[0], s[1], value, Status.valueOf(s[3]));
        }
    }

    private static enum Status {
        PAID,
        PENDING,
        CANCELLED,
    };
}
