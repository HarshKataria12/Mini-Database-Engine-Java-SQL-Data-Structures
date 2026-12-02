package com.harshkataria.minidb.storage;

/** Physical address of a row: heap page number and slot number inside that page. */
public record RecordId(int page, int slot) implements Comparable<RecordId> {
    /** Sorts before every real record id; used as a probe for the start of a key range. */
    public static final RecordId MIN = new RecordId(-1, -1);

    @Override
    public int compareTo(RecordId o) {
        int c = Integer.compare(page, o.page);
        return c != 0 ? c : Integer.compare(slot, o.slot);
    }

    @Override
    public String toString() {
        return "(" + page + "," + slot + ")";
    }
}
