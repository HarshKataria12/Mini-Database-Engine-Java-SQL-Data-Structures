package com.harshkataria.minidb.exec;

import com.harshkataria.minidb.catalog.IndexInfo;
import com.harshkataria.minidb.index.BPlusTree;

/** A B+ Tree bound to a table column, plus planner statistics. */
public final class TableIndex {
    public final IndexInfo info;
    public final int column;
    public final BPlusTree tree;
    /** Number of distinct keys at the last ANALYZE. */
    public volatile long distinctKeys = 1;
    public volatile Object minKey;
    public volatile Object maxKey;

    TableIndex(IndexInfo info, int column, BPlusTree tree) {
        this.info = info;
        this.column = column;
        this.tree = tree;
    }

    void refreshStats() {
        distinctKeys = Math.max(1, tree.countDistinctKeys());
        minKey = tree.minKey();
        maxKey = tree.maxKey();
    }
}
