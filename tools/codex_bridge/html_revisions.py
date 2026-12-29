"""Keep verified versions of each workspace HTML file in the bridge database."""
from contextlib import closing
import hashlib
import os
from pathlib import Path
import sqlite3
import stat
import time
import uuid

from artifacts import read_html_bytes


HISTORY_LIMIT = 10


class HtmlRevisionError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


def conversation_key(user):
    return hashlib.sha256(user.encode()).hexdigest()


class HtmlRevisions:
    def __init__(self, database, workspace):
        self.database = database
        self.workspace = Path(workspace).resolve()
        with closing(self._connect()) as db, db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS html_artifacts (
                    id TEXT PRIMARY KEY, workspace TEXT NOT NULL, path TEXT NOT NULL,
                    UNIQUE (workspace, path)
                );
                CREATE TABLE IF NOT EXISTS html_artifact_chats (
                    artifact TEXT NOT NULL, chat TEXT NOT NULL, PRIMARY KEY (artifact, chat)
                );
                CREATE TABLE IF NOT EXISTS html_revisions (
                    artifact TEXT NOT NULL, version INTEGER NOT NULL, digest TEXT NOT NULL,
                    contents BLOB NOT NULL, created_at INTEGER NOT NULL, restored_from INTEGER,
                    PRIMARY KEY (artifact, version)
                );
            """)

    def _connect(self):
        db = sqlite3.connect(self.database)
        db.row_factory = sqlite3.Row
        return db

    def record(self, chat, verified):
        """Return attachment metadata for the exact bytes checked by the bridge."""
        if not verified:
            return {}
        attachments = {}
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            for path, (digest, contents) in verified.items():
                db.execute("INSERT OR IGNORE INTO html_artifacts VALUES (?, ?, ?)",
                           (uuid.uuid4().hex, str(self.workspace), path))
                artifact = db.execute("SELECT id FROM html_artifacts WHERE workspace = ? AND path = ?",
                                      (str(self.workspace), path)).fetchone()["id"]
                db.execute("INSERT OR IGNORE INTO html_artifact_chats VALUES (?, ?)", (artifact, chat))
                latest = self._version(db, artifact, "latest")
                version = latest["version"] if latest and latest["digest"] == digest else self._append(
                    db, artifact, latest, digest, contents)
                attachments[path] = {"id": artifact, "path": path, "version": version}
        return attachments

    def saved(self, chat, paths, *, legacy_chat=None):
        """Find the most recent confirmed source for attachments to failed edits."""
        result = {}
        with closing(self._connect()) as db:
            for path in sorted(paths):
                artifact = db.execute("""
                    SELECT a.id FROM html_artifacts a JOIN html_artifact_chats c ON c.artifact = a.id
                    WHERE a.workspace = ? AND a.path = ? AND c.chat IN (?, ?)
                """, (str(self.workspace), path, chat, legacy_chat)).fetchone()
                if artifact:
                    row = self._version(db, artifact["id"], "latest")
                    result[path] = ({"id": artifact["id"], "path": path, "version": row["version"]},
                                    (row["digest"], row["contents"].decode("utf-8-sig")))
        return result

    def _artifact(self, db, chat, artifact, legacy_chat):
        row = db.execute("""
            SELECT a.path FROM html_artifacts a JOIN html_artifact_chats c ON c.artifact = a.id
            WHERE a.workspace = ? AND a.id = ? AND c.chat IN (?, ?)
        """, (str(self.workspace), artifact, chat, legacy_chat)).fetchone()
        if not row:
            raise HtmlRevisionError(404, "このチャットのHTML履歴が見つかりません。")
        return row["path"]

    @staticmethod
    def _version(db, artifact, version):
        if version == "latest":
            return db.execute("SELECT * FROM html_revisions WHERE artifact = ? ORDER BY version DESC LIMIT 1",
                              (artifact,)).fetchone()
        return db.execute("SELECT * FROM html_revisions WHERE artifact = ? AND version = ?",
                          (artifact, version)).fetchone()

    @staticmethod
    def _append(db, artifact, latest, digest, contents, restored_from=None):
        version = latest["version"] + 1 if latest else 1
        db.execute("INSERT INTO html_revisions VALUES (?, ?, ?, ?, ?, ?)",
                   (artifact, version, digest, contents, time.time_ns() // 1_000_000, restored_from))
        db.execute("DELETE FROM html_revisions WHERE artifact = ? AND version <= ?",
                   (artifact, version - HISTORY_LIMIT))
        return version

    def read(self, chat, artifact, version=None, *, legacy_chat=None):
        with closing(self._connect()) as db:
            self._artifact(db, chat, artifact, legacy_chat)
            if version is None:
                rows = db.execute("""
                    SELECT version, created_at, restored_from FROM html_revisions
                    WHERE artifact = ? ORDER BY version DESC
                """, (artifact,))
                return {"versions": [dict(row) for row in rows]}
            row = self._version(db, artifact, version)
            if not row:
                raise HtmlRevisionError(404, "指定された版は履歴に残っていません。")
            return {"version": row["version"], "source": row["contents"].decode("utf-8")}

    def restore(self, chat, artifact, version, expected_version, *, legacy_chat=None):
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            name = self._artifact(db, chat, artifact, legacy_chat)
            latest = self._version(db, artifact, "latest")
            if latest["version"] != expected_version:
                raise HtmlRevisionError(409, "新しい版が保存されました。履歴を開き直してください。")
            row = self._version(db, artifact, version)
            if not row:
                raise HtmlRevisionError(404, "指定された版は履歴に残っていません。")
            path = self.workspace / name
            current = read_html_bytes(self.workspace, path)
            if current is None and os.path.lexists(path):
                raise HtmlRevisionError(409, "PC上のHTMLを安全に更新できません。")
            if current == row["contents"] and latest["digest"] == row["digest"]:
                return {"version": latest["version"]}
            restored = self._append(db, artifact, latest, row["digest"], row["contents"], restored_from=version)
            try:
                self._replace(path, row["contents"])
            except OSError as error:
                raise HtmlRevisionError(409, "PC上のHTMLを復元できませんでした。") from error
            try:
                db.commit()
            except sqlite3.Error:
                self._replace(path, current)
                raise
            return {"version": restored}

    def _replace(self, path, contents):
        # Open directories without following symlinks, and rename in the same directory.
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        parent = os.open(self.workspace, flags)
        try:
            for part in path.parent.relative_to(self.workspace).parts:
                child = os.open(part, flags, dir_fd=parent)
                os.close(parent)
                parent = child
            mode = 0o600
            try:
                info = os.stat(path.name, dir_fd=parent, follow_symlinks=False)
            except FileNotFoundError:
                info = None
            if info is not None:
                if not stat.S_ISREG(info.st_mode):
                    raise OSError("HTML destination is not a regular file")
                mode = stat.S_IMODE(info.st_mode) & 0o777
            if contents is None:
                os.unlink(path.name, dir_fd=parent)
                return
            temporary = f".lami-restore-{uuid.uuid4().hex}"
            fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, mode, dir_fd=parent)
            try:
                with os.fdopen(fd, "wb") as output:
                    os.fchmod(output.fileno(), mode)
                    output.write(contents)
                    output.flush()
                    os.fsync(output.fileno())
                os.replace(temporary, path.name, src_dir_fd=parent, dst_dir_fd=parent)
            finally:
                try:
                    os.unlink(temporary, dir_fd=parent)
                except FileNotFoundError:
                    pass
        finally:
            os.close(parent)
