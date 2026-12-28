"""Works out again what each customer has bought. The scheduler runs it every night."""
from db import connect


def refresh_customer_totals():
    with connect() as conn:
        conn.execute("DELETE FROM reporting.customer_totals")
        conn.execute(
            """
            INSERT INTO reporting.customer_totals
                (customer_id, customer_since, order_count, lifetime_value, average_order_value, last_order_at, loyalty_points)
            SELECT c.id, c.created_at::date, COUNT(*), SUM(o.gross_total), AVG(o.gross_total), MAX(o.placed_at), FLOOR(SUM(o.gross_total) / 10)
            FROM sales.customers c
            JOIN sales.orders o ON o.customer_id = c.id
            WHERE o.status <> 'cancelled'
            GROUP BY c.id, c.created_at
            """
        )
        conn.execute("SELECT reporting.refresh_segments()")


if __name__ == "__main__":
    refresh_customer_totals()
