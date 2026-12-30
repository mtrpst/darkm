package darkm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/** Local durable storage for jobs, runs, output and automations. */
public final class Store implements AutoCloseable {
    private final Connection db;
    private final ObjectMapper json = new ObjectMapper();

    public Store(Path file) throws Exception {
        Files.createDirectories(file.toAbsolutePath().getParent());
        db = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (Statement s = db.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS records (kind TEXT NOT NULL, id TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(kind,id))");
            s.execute("CREATE TABLE IF NOT EXISTS events (seq INTEGER PRIMARY KEY AUTOINCREMENT, run TEXT NOT NULL, data TEXT NOT NULL)");
        }
    }

    public synchronized void put(String kind, String id, JsonNode value) throws Exception {
        try (PreparedStatement p = db.prepareStatement("INSERT INTO records(kind,id,data) VALUES(?,?,?) ON CONFLICT(kind,id) DO UPDATE SET data=excluded.data")) {
            p.setString(1, kind); p.setString(2, id); p.setString(3, value.toString()); p.executeUpdate();
        }
    }

    public synchronized ObjectNode get(String kind, String id) throws Exception {
        try (PreparedStatement p = db.prepareStatement("SELECT data FROM records WHERE kind=? AND id=?")) {
            p.setString(1, kind); p.setString(2, id);
            try (ResultSet r = p.executeQuery()) { return r.next() ? (ObjectNode) json.readTree(r.getString(1)) : null; }
        }
    }

    public synchronized List<ObjectNode> list(String kind) throws Exception {
        List<ObjectNode> records = new ArrayList<>();
        try (PreparedStatement p = db.prepareStatement("SELECT data FROM records WHERE kind=? ORDER BY rowid DESC")) {
            p.setString(1, kind);
            try (ResultSet r = p.executeQuery()) { while (r.next()) records.add((ObjectNode) json.readTree(r.getString(1))); }
        }
        return records;
    }

    public synchronized void delete(String kind, String id) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("DELETE FROM records WHERE kind=? AND id=?")) {
            p.setString(1, kind); p.setString(2, id); p.executeUpdate();
        }
    }

    public synchronized void event(String run, JsonNode event) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("INSERT INTO events(run,data) VALUES(?,?)")) {
            p.setString(1, run); p.setString(2, event.toString()); p.executeUpdate();
        }
    }

    public synchronized void deleteEvents(String run) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("DELETE FROM events WHERE run=?")) {
            p.setString(1, run); p.executeUpdate();
        }
    }

    public synchronized List<ObjectNode> events(String run, long after) throws Exception {
        List<ObjectNode> events = new ArrayList<>();
        try (PreparedStatement p = db.prepareStatement("SELECT seq,data FROM events WHERE run=? AND seq>? ORDER BY seq LIMIT 128")) {
            p.setString(1, run); p.setLong(2, after);
            try (ResultSet r = p.executeQuery()) { while (r.next()) { ObjectNode event = (ObjectNode) json.readTree(r.getString(2)); event.put("seq", r.getLong(1)); events.add(event); } }
        }
        return events;
    }

    synchronized List<String> recentOutput(String run) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (PreparedStatement p = db.prepareStatement("""
                SELECT json_extract(data, '$.data') FROM events
                WHERE run=? AND json_extract(data, '$.type')='process.output'
                ORDER BY seq DESC LIMIT 8
                """)) {
            p.setString(1, run);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) lines.addFirst(r.getString(1));
            }
        }
        return lines;
    }

    public synchronized void close() throws SQLException { db.close(); }
}
