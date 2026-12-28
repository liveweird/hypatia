"""The database connection and two small helpers."""
import os

import psycopg
from psycopg.rows import dict_row


def connect():
    return psycopg.connect(os.environ["DATABASE_URL"], row_factory=dict_row)


def one(conn, sql, *params):
    return conn.execute(sql, params).fetchone()


def many(conn, sql, *params):
    return conn.execute(sql, params).fetchall()
