package ua.haponov.services;

/** Путь к журналу изменился, и не подтверждено, что это тот же журнал. */
class JournalChangedException extends RuntimeException {

    private final JournalChange change;

    JournalChangedException(JournalChange change) {
        super("Journal path has changed from '" + change.previousPath() + "' to '" + change.currentPath()
                + "' and it is not confirmed to be the same journal. Migration and journal cleanup are stopped. "
                + "Check that the journals of different bases are not mixed up; if the new path is correct, "
                + "confirm it on the logs page" + (change.continueFrom() == null ? ""
                : ". After that only the records since " + change.continueFrom() + " will be loaded: transfer everything "
                + "you need from the previous journal first"));
        this.change = change;
    }

    JournalChange change() {
        return change;
    }
}
