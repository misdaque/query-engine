-- Synthetic lending records. A null return date means a book is still on loan.
CREATE SCHEMA library;

CREATE TABLE library.branches (
    branch_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    branch_name varchar(100) NOT NULL UNIQUE,
    city varchar(60) NOT NULL
);

CREATE TABLE library.authors (
    author_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    author_name varchar(100) NOT NULL
);

CREATE TABLE library.books (
    book_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    author_id integer NOT NULL REFERENCES library.authors (author_id),
    title varchar(150) NOT NULL,
    genre varchar(60) NOT NULL
);

CREATE TABLE library.members (
    member_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_name varchar(100) NOT NULL,
    joined_on date NOT NULL
);

CREATE TABLE library.loans (
    loan_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id integer NOT NULL REFERENCES library.members (member_id),
    book_id integer NOT NULL REFERENCES library.books (book_id),
    branch_id integer NOT NULL REFERENCES library.branches (branch_id),
    borrowed_on date NOT NULL,
    due_on date NOT NULL CHECK (due_on >= borrowed_on),
    returned_on date CHECK (returned_on >= borrowed_on)
);

CREATE INDEX idx_books_author ON library.books (author_id);
CREATE INDEX idx_loans_member ON library.loans (member_id);
CREATE INDEX idx_loans_book ON library.loans (book_id);
CREATE INDEX idx_loans_branch ON library.loans (branch_id);

INSERT INTO library.branches (branch_name, city)
VALUES ('Whitefield', 'Bangalore'), ('Indiranagar', 'Bangalore'), ('Bandra', 'Mumbai'),
       ('Jubilee Hills', 'Hyderabad'), ('Adyar', 'Chennai');

INSERT INTO library.authors (author_name)
SELECT 'Author ' || n FROM generate_series(1, 50) AS n;

INSERT INTO library.books (author_id, title, genre)
SELECT 1 + n % 50, 'Book ' || n,
       (ARRAY['History','Fiction','Science','Technology','Poetry'])[1 + (n / 7) % 5]
FROM generate_series(1, 500) AS n;

INSERT INTO library.members (member_name, joined_on)
SELECT 'Member ' || n, DATE '2024-01-01' + n % 365
FROM generate_series(1, 1000) AS n;

WITH borrowing AS (
    SELECT n, DATE '2025-01-01' + (n * 19 % 700) AS borrowed
    FROM generate_series(1, 5000) AS n
)
INSERT INTO library.loans (member_id, book_id, branch_id, borrowed_on, due_on, returned_on)
SELECT 1 + (n * 17 + n / 11) % 1000, 1 + (n * 23 + n / 7) % 500,
       1 + n % 5, borrowed, borrowed + 14,
       CASE WHEN n % 8 <> 0 THEN borrowed + 1 + n % 21 END
FROM borrowing;
