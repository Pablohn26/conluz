#!/bin/bash
# Creates the application role and database on the first start of the PostgreSQL container.
#
# The reference script in deploy/ creates the role `luz` with the literal password 'blank' and an
# extra conluz_db_test database, which is useful for development and not for a server. Here the
# password comes from the environment and only conluz_db is created.
set -e

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<-EOSQL
  CREATE ROLE conluz LOGIN PASSWORD '${CONLUZ_DB_PASSWORD}';
  CREATE DATABASE conluz_db OWNER conluz;
EOSQL
