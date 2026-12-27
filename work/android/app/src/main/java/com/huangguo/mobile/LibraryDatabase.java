package com.huangguo.mobile;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.PrimaryKey;
import androidx.room.Query;
import androidx.room.Room;
import androidx.room.RoomDatabase;

import java.util.List;

@Database(entities = {LibraryDatabase.Entry.class, LibraryDatabase.Search.class,
        LibraryDatabase.MigrationFlag.class}, version = 1, exportSchema = false)
abstract class LibraryDatabase extends RoomDatabase {
    private static LibraryDatabase instance;

    static synchronized LibraryDatabase get(Context context) {
        if (instance == null) {
            instance = Room.databaseBuilder(context.getApplicationContext(), LibraryDatabase.class,
                    "library.db").build();
        }
        return instance;
    }

    abstract Records records();

    // 收藏和点赞是整部影片的标记，episode 固定为 0。进度从第 1 集开始。
    @Entity(tableName = "entries", primaryKeys = {"source", "kind", "id", "episode"},
            indices = @Index({"source", "kind", "at"}))
    static class Entry {
        @NonNull public String source = "";
        @NonNull public String kind = "";
        @NonNull public String id = "";
        public int episode;
        public long at;
        @NonNull public String title = "";
        @NonNull public String cover = "";
        public int episodeCount;
        public long position;
        public long duration;
        public boolean completed;
    }

    @Entity(tableName = "searches", primaryKeys = {"source", "normalized"})
    static class Search {
        @NonNull public String source = "";
        @NonNull public String normalized = "";
        @NonNull public String word = "";
        public long at;
    }

    @Entity(tableName = "migrations")
    static class MigrationFlag {
        @PrimaryKey @NonNull public String name;

        MigrationFlag(@NonNull String name) {
            this.name = name;
        }
    }

    @Dao
    interface Records {
        @Query("SELECT EXISTS(SELECT 1 FROM migrations WHERE name = :name)")
        boolean migrated(String name);

        @Insert(onConflict = OnConflictStrategy.IGNORE)
        void mark(MigrationFlag migration);

        @Query("DELETE FROM migrations WHERE name LIKE 'claim-v1:%'")
        void resetClaims();

        @Query("SELECT COUNT(DISTINCT id) FROM entries WHERE source=:source AND kind='progress'")
        int progressCount(String source);

        @Query("SELECT (SELECT COUNT(*) FROM entries WHERE source=:source) + (SELECT COUNT(*) FROM searches WHERE source=:source)")
        int legacyCount(String source);

        @Query("SELECT * FROM entries WHERE source=:source ORDER BY kind, at DESC, id, episode")
        List<Entry> entries(String source);

        @Query("SELECT * FROM entries WHERE source=:source AND kind=:kind AND id=:id AND episode=:episode")
        Entry find(String source, String kind, String id, int episode);

        @Query("SELECT * FROM entries WHERE source=:source AND kind='progress' AND id=:id ORDER BY at DESC, episode DESC LIMIT 1")
        Entry latest(String source, String id);

        @Query("SELECT * FROM entries WHERE source=:source AND kind='progress' AND id=:id ORDER BY episode")
        List<Entry> episodes(String source, String id);

        @Query("SELECT COALESCE(MAX(at),0) FROM entries WHERE source=:source AND kind=:kind")
        long lastTime(String source, String kind);

        @Query("SELECT * FROM entries WHERE source=:source AND kind=:kind ORDER BY at DESC, id")
        List<Entry> marks(String source, String kind);

        // 先过滤过短的播放，再按剧取最新可见集；同一毫秒写入时按集号决胜。
        @Query("SELECT * FROM entries e WHERE source=:source AND kind='progress' AND (completed OR position>5000) " +
                "AND episode=(SELECT episode FROM entries p WHERE p.source=e.source AND p.kind=e.kind AND p.id=e.id " +
                "AND (completed OR position>5000) ORDER BY at DESC, episode DESC LIMIT 1) ORDER BY at DESC, id")
        List<Entry> history(String source);

        @Query("SELECT * FROM entries ORDER BY source, kind, id, episode")
        List<Entry> allEntries();

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void put(Entry entry);

        @Query("DELETE FROM entries WHERE source=:source AND kind=:kind AND id=:id")
        int remove(String source, String kind, String id);

        @Query("DELETE FROM entries WHERE source=:source AND kind=:kind AND id=:id AND episode=:episode")
        void removeEntry(String source, String kind, String id, int episode);

        @Query("DELETE FROM searches WHERE source=:source AND normalized=:normalized")
        void removeSearch(String source, String normalized);

        @Query("DELETE FROM entries WHERE source=:source AND kind=:kind")
        void clear(String source, String kind);

        @Query("DELETE FROM entries WHERE source=:source AND kind='progress' AND id IN " +
                "(SELECT id FROM entries WHERE source=:source AND kind='progress' GROUP BY id ORDER BY MAX(at) DESC, id LIMIT -1 OFFSET 50)")
        void trimProgress(String source);

        @Query("SELECT * FROM searches WHERE source=:source ORDER BY at DESC, normalized")
        List<Search> searches(String source);

        @Query("SELECT * FROM searches ORDER BY source, at DESC, normalized")
        List<Search> allSearches();

        @Query("SELECT COALESCE(MAX(at),0) FROM searches WHERE source=:source")
        long lastSearch(String source);

        @Query("SELECT COALESCE(MAX(at),0) FROM searches WHERE source=:source AND normalized=:normalized")
        long searchTime(String source, String normalized);

        @Query("SELECT * FROM searches WHERE source=:source AND normalized=:normalized")
        Search findSearch(String source, String normalized);

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void put(Search search);

        @Query("DELETE FROM searches WHERE source=:source AND normalized IN " +
                "(SELECT normalized FROM searches WHERE source=:source ORDER BY at DESC, normalized LIMIT -1 OFFSET 20)")
        void trimSearch(String source);

        @Query("DELETE FROM searches WHERE source=:source")
        void clearSearch(String source);

        @Query("DELETE FROM entries")
        void resetEntries();

        @Query("DELETE FROM searches")
        void resetSearch();
    }
}
