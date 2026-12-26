package app.dodb.smd.eventstore.storage;

import app.dodb.smd.api.event.Subject;

import java.util.List;

public interface EventStorage {

    void append(NewEvent event);

    Cursor<StoredEvent> load(long afterGlobalPosition, int limit);

    List<StoredEvent> loadSubjectStream(Subject subject);

    default List<StoredEvent> loadSubjectStream(Subject subject, long afterVersion) {
        return loadSubjectStream(subject).stream()
            .filter(event -> event.subjectVersion().orElseThrow() > afterVersion)
            .toList();
    }
}
