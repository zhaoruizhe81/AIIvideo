package com.huangguo.mobile;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.Insert;
import androidx.room.PrimaryKey;
import androidx.room.Query;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.Update;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** 与片单备份分开，源地址、请求头和本机文件标识只留在设备上。 */
@Database(entities = OfflineDatabase.Item.class, version = 1, exportSchema = false)
abstract class OfflineDatabase extends RoomDatabase {
    private static OfflineDatabase instance;

    static synchronized Records records(Context context) {
        if (instance == null) {
            instance = Room.databaseBuilder(context.getApplicationContext(), OfflineDatabase.class,
                    "offline.db").build();
        }
        return instance.tasks();
    }

    abstract Records tasks();

    @Entity(tableName = "tasks", indices = @Index(value = {"source", "id", "episode"}, unique = true))
    static class Item {
        @PrimaryKey @NonNull public String token = "";
        @NonNull public String source = "", id = "", title = "", sourceName = "";
        @NonNull public String status = "queued", error = "", url = "", profile = "";
        public int episode, height;
        public long bytes, total, position, duration;
        public boolean wifi, completed;

        JSONObject json() throws JSONException {
            return new JSONObject().put("key", token).put("id", id).put("episode", episode)
                    .put("source", source).put("sourceName", sourceName).put("title", title).put("cover", "")
                    .put("status", status).put("error", error).put("height", height).put("wifi", wifi)
                    .put("bytes", bytes).put("total", total).put("position", position)
                    .put("duration", duration).put("completed", completed);
        }

        boolean pending() {
            return "queued".equals(status) || "waiting".equals(status) || "running".equals(status);
        }
    }

    @Dao interface Records {
        @Query("SELECT * FROM tasks ORDER BY rowid") List<Item> all();
        @Query("SELECT * FROM tasks WHERE token=:key") Item find(String key);
        @Query("SELECT * FROM tasks WHERE source=:source AND id=:id AND episode=:ep")
        Item episode(String source, String id, int ep);
        @Query("SELECT EXISTS(SELECT 1 FROM tasks WHERE status IN ('queued','waiting','running'))")
        boolean pending();
        @Query("SELECT * FROM tasks WHERE status IN ('queued','waiting','running') ORDER BY rowid")
        List<Item> queue();
        @Insert void insert(Item item);
        @Update void update(Item item);
        @Query("DELETE FROM tasks WHERE token=:key") void delete(String key);
        @Query("UPDATE tasks SET position=:position,duration=:duration,completed=:completed WHERE token=:key AND status='done'")
        void progress(String key, long position, long duration, boolean completed);
    }
}
