"""The best customers, as a CSV file the sales team downloads."""
import csv
import logging

from db import connect, many

log = logging.getLogger(__name__)


def top_customers_report(out):
    with connect() as conn:
        rows = many(
            conn,
            """
            SELECT c.email, c.first_name || ' ' || c.last_name AS name, t.lifetime_value
            FROM reporting.customer_totals t
            JOIN sales.customers c ON c.id = t.customer_id
            ORDER BY t.lifetime_value DESC
            LIMIT 20
            """,
        )
    writer = csv.writer(out)
    writer.writerow(["rank", "email", "name", "lifetime value"])
    for rank, row in enumerate(rows, start=1):
        writer.writerow([rank, row["email"], row["name"], row["lifetime_value"]])
    log.info("Top customers report written")
