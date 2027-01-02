package com.raghudinesht.openchat;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Fully offline SQLite persistence for conversations and messages.
 */
public final class ChatDatabase extends SQLiteOpenHelper {

    private static final String DB_NAME = "openchat.db";
    private static final int DB_VERSION = 2;

    private static final String T_CONVS = "conversations";
    private static final String T_MSGS = "messages";

    public ChatDatabase(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + T_CONVS + " ("
                + "id TEXT PRIMARY KEY,"
                + "title TEXT NOT NULL,"
                + "model_id TEXT NOT NULL,"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL"
                + ")");

        db.execSQL("CREATE TABLE " + T_MSGS + " ("
                + "id TEXT PRIMARY KEY,"
                + "conversation_id TEXT NOT NULL,"
                + "role TEXT NOT NULL,"
                + "content TEXT NOT NULL,"
                + "reasoning TEXT NOT NULL DEFAULT '',"
                + "reasoning_ms INTEGER NOT NULL DEFAULT 0,"
                + "model_id TEXT,"
                + "status TEXT NOT NULL,"
                + "created_at INTEGER NOT NULL,"
                + "FOREIGN KEY (conversation_id) REFERENCES " + T_CONVS + "(id) ON DELETE CASCADE"
                + ")");

        db.execSQL("CREATE INDEX idx_msgs_conv_time ON " + T_MSGS + " (conversation_id, created_at)");
        db.execSQL("CREATE INDEX idx_convs_updated ON " + T_CONVS + " (updated_at DESC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE " + T_MSGS + " ADD COLUMN reasoning TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE " + T_MSGS + " ADD COLUMN reasoning_ms INTEGER NOT NULL DEFAULT 0");
        }
    }

    public Models.Conversation createConversation(String title, String modelId) {
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        String safeTitle = (title == null || title.trim().isEmpty()) ? "New chat" : title.trim();
        String safeModel = (modelId == null || modelId.trim().isEmpty())
                ? SecureKeyStore.FALLBACK_DEFAULT_MODEL : modelId.trim();

        ContentValues cv = new ContentValues();
        cv.put("id", id);
        cv.put("title", safeTitle);
        cv.put("model_id", safeModel);
        cv.put("created_at", now);
        cv.put("updated_at", now);
        getWritableDatabase().insertOrThrow(T_CONVS, null, cv);
        return new Models.Conversation(id, safeTitle, safeModel, now, now);
    }

    public Models.Conversation getConversation(String id) {
        if (id == null) return null;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, title, model_id, created_at, updated_at FROM " + T_CONVS + " WHERE id = ?",
                new String[]{id});
        try {
            if (c.moveToFirst()) {
                return readConversation(c);
            }
            return null;
        } finally {
            c.close();
        }
    }

    public List<Models.Conversation> listConversations(String query) {
        List<Models.Conversation> list = new ArrayList<>();
        Cursor c;
        if (query != null && !query.trim().isEmpty()) {
            String like = "%" + query.trim() + "%";
            c = getReadableDatabase().rawQuery(
                    "SELECT DISTINCT c.id, c.title, c.model_id, c.created_at, c.updated_at "
                            + "FROM " + T_CONVS + " c "
                            + "LEFT JOIN " + T_MSGS + " m ON m.conversation_id = c.id "
                            + "WHERE c.title LIKE ? OR m.content LIKE ? "
                            + "ORDER BY c.updated_at DESC",
                    new String[]{like, like});
        } else {
            c = getReadableDatabase().rawQuery(
                    "SELECT id, title, model_id, created_at, updated_at FROM " + T_CONVS
                            + " ORDER BY updated_at DESC",
                    null);
        }
        try {
            while (c.moveToNext()) {
                list.add(readConversation(c));
            }
        } finally {
            c.close();
        }
        return list;
    }

    public void renameConversation(String id, String newTitle) {
        if (id == null || newTitle == null || newTitle.trim().isEmpty()) return;
        ContentValues cv = new ContentValues();
        cv.put("title", newTitle.trim());
        getWritableDatabase().update(T_CONVS, cv, "id = ?", new String[]{id});
    }

    public void updateConversationModel(String id, String modelId) {
        if (id == null || modelId == null || modelId.trim().isEmpty()) return;
        ContentValues cv = new ContentValues();
        cv.put("model_id", modelId.trim());
        getWritableDatabase().update(T_CONVS, cv, "id = ?", new String[]{id});
    }

    public void deleteConversation(String id) {
        if (id == null) return;
        getWritableDatabase().delete(T_CONVS, "id = ?", new String[]{id});
    }

    public void clearAll() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete(T_MSGS, null, null);
            db.delete(T_CONVS, null, null);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public Models.Message addMessage(String conversationId, String role, String content,
                                     String modelId, String status) {
        return addMessage(conversationId, role, content, "", 0L, modelId, status);
    }

    public Models.Message addMessage(String conversationId, String role, String content,
                                     String reasoning, long reasoningMs,
                                     String modelId, String status) {
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        SQLiteDatabase db = getWritableDatabase();

        String safeContent = content == null ? "" : content;
        String safeReasoning = reasoning == null ? "" : reasoning;
        String safeStatus = status == null ? Models.Message.STATUS_OK : status;

        ContentValues cv = new ContentValues();
        cv.put("id", id);
        cv.put("conversation_id", conversationId);
        cv.put("role", role);
        cv.put("content", safeContent);
        cv.put("reasoning", safeReasoning);
        cv.put("reasoning_ms", reasoningMs);
        cv.put("model_id", modelId);
        cv.put("status", safeStatus);
        cv.put("created_at", now);
        db.insertOrThrow(T_MSGS, null, cv);

        ContentValues convUpdate = new ContentValues();
        convUpdate.put("updated_at", now);
        db.update(T_CONVS, convUpdate, "id = ?", new String[]{conversationId});

        return new Models.Message(id, conversationId, role, safeContent, safeReasoning,
                reasoningMs, modelId, safeStatus, now);
    }

    public void updateMessage(String messageId, String content, String status) {
        updateMessage(messageId, content, "", 0L, status);
    }

    public void updateMessage(String messageId, String content, String reasoning,
                              long reasoningMs, String status) {
        if (messageId == null) return;
        ContentValues cv = new ContentValues();
        cv.put("content", content == null ? "" : content);
        cv.put("reasoning", reasoning == null ? "" : reasoning);
        cv.put("reasoning_ms", Math.max(0L, reasoningMs));
        cv.put("status", status == null ? Models.Message.STATUS_OK : status);
        getWritableDatabase().update(T_MSGS, cv, "id = ?", new String[]{messageId});
    }

    public void deleteMessage(String messageId) {
        if (messageId == null) return;
        getWritableDatabase().delete(T_MSGS, "id = ?", new String[]{messageId});
    }

    public List<Models.Message> getMessages(String conversationId) {
        List<Models.Message> list = new ArrayList<>();
        if (conversationId == null) return list;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, conversation_id, role, content, reasoning, reasoning_ms, model_id, status, created_at "
                        + "FROM " + T_MSGS + " WHERE conversation_id = ? "
                        + "ORDER BY created_at ASC, rowid ASC",
                new String[]{conversationId});
        try {
            while (c.moveToNext()) {
                list.add(new Models.Message(
                        c.getString(0),
                        c.getString(1),
                        c.getString(2),
                        c.getString(3),
                        c.getString(4),
                        c.getLong(5),
                        c.getString(6),
                        c.getString(7),
                        c.getLong(8)
                ));
            }
        } finally {
            c.close();
        }
        return list;
    }

    private Models.Conversation readConversation(Cursor c) {
        return new Models.Conversation(
                c.getString(0),
                c.getString(1),
                c.getString(2),
                c.getLong(3),
                c.getLong(4)
        );
    }
}
