#!/bin/bash
# Creates the database, the unprivileged user and the retention policies on the first start of the
# InfluxDB container. The application never uses the admin user.
set -e

influxadmin() {
  influx -username "${INFLUXDB_ADMIN_USER}" -password "${INFLUXDB_ADMIN_PASSWORD}" -execute "$1"
}

influxadmin "CREATE DATABASE conluz_db"
influxadmin "CREATE USER ${CONLUZ_INFLUX_USER} WITH PASSWORD '${CONLUZ_INFLUX_PASSWORD}'"
influxadmin "GRANT ALL ON conluz_db TO ${CONLUZ_INFLUX_USER}"
influxadmin "CREATE RETENTION POLICY one_month ON conluz_db DURATION 30d REPLICATION 1"
influxadmin "CREATE RETENTION POLICY one_year ON conluz_db DURATION 365d REPLICATION 1"
influxadmin "CREATE RETENTION POLICY forever ON conluz_db DURATION INF REPLICATION 1 DEFAULT"
