-- PostgreSQL's init directory runs only on a new volume.
\getenv app_owner FH_DB_OWNER
\getenv app_password FH_DB_PASSWORD
CREATE ROLE :"app_owner" LOGIN PASSWORD :'app_password';
ALTER DATABASE financial_helper OWNER TO :"app_owner";
