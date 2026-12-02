-- A guided tour of MiniDB Studio.  Run it with:
--   java -jar target/minidb-studio.jar run examples/demo.sql --db /tmp/minidb-tour

CREATE TABLE authors (
  id    INT PRIMARY KEY,
  name  VARCHAR(60) NOT NULL,
  born  INT
);

CREATE TABLE books (
  id        INT PRIMARY KEY,
  title     VARCHAR(100) NOT NULL,
  author_id INT NOT NULL,
  year      INT,
  price     DOUBLE
);

CREATE INDEX idx_books_author ON books(author_id);

INSERT INTO authors VALUES
  (1, 'Ursula K. Le Guin', 1929),
  (2, 'Stanislaw Lem',     1921),
  (3, 'Octavia Butler',    1947),
  (4, 'N. K. Jemisin',     1972);

INSERT INTO books VALUES
  (1, 'The Dispossessed',          1, 1974, 11.50),
  (2, 'A Wizard of Earthsea',      1, 1968,  9.99),
  (3, 'Solaris',                   2, 1961, 10.25),
  (4, 'The Cyberiad',              2, 1965,  8.75),
  (5, 'Kindred',                   3, 1979, 12.00),
  (6, 'Parable of the Sower',      3, 1993, 13.40),
  (7, 'The Fifth Season',          4, 2015, 14.99);

-- Joins, grouping and ordering
SELECT a.name, COUNT(*) AS titles, ROUND(AVG(b.price), 2) AS avg_price
FROM authors a JOIN books b ON b.author_id = a.id
GROUP BY a.name
ORDER BY titles DESC, a.name;

-- The planner uses the B+ Tree for key lookups ...
EXPLAIN SELECT * FROM books WHERE id = 5;

-- ... and picks an index nested-loop join when the outer side is selective.
EXPLAIN ANALYZE
SELECT b.title FROM authors a JOIN books b ON b.author_id = a.id WHERE a.id = 3;

-- Transactions: a rolled-back change leaves no trace (including in the indexes)
BEGIN;
UPDATE books SET price = price * 2 WHERE author_id = 1;
DELETE FROM books WHERE year < 1970;
SELECT COUNT(*) AS inside_txn FROM books;
ROLLBACK;
SELECT COUNT(*) AS after_rollback FROM books;

-- Constraints (this last statement fails on purpose: duplicate primary key)
INSERT INTO books VALUES (1, 'Duplicate id', 1, 2000, 1.0);
