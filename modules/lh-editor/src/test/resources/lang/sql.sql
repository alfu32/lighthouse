-- comment
SELECT id, COUNT(*) AS n, 'it''s' FROM users /* block
comment */ WHERE age >= 18 AND name LIKE "x%"
GROUP BY id LIMIT 10;
CREATE TABLE t (id INT PRIMARY KEY, name VARCHAR(20));
