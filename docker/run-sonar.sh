#!/bin/bash

cd "$(dirname "$0")"
docker compose -f sonar-compose.yml up -d

echo "SonarQube starting at http://localhost:9000"
echo "Default credentials: admin / <set SONAR_PASS env var>"
