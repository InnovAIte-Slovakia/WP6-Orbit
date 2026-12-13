#!/bin/bash

set -e

SONAR_HOST="${SONAR_HOST:-http://localhost:9000}"
SONAR_USER="${SONAR_USER:-admin}"
SONAR_PASS="${SONAR_PASS:-}"
PROJECT_KEY="${PROJECT_KEY:-orbit}"

if [[ -z "$SONAR_PASS" ]]; then
  echo "❌ Error: SONAR_PASS is not set."
  echo "   Run with: SONAR_PASS=<password> ./sonar-rescan.sh"
  exit 1
fi

SCRIPT_DIR="$(dirname "$0")"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
FRONTEND_DIR="$PROJECT_DIR/frontend"

echo "Generating SonarQube token..."
RESPONSE=$(curl -s -u "$SONAR_USER:$SONAR_PASS" -X POST "$SONAR_HOST/api/user_tokens/generate?name=cli-scan-$(date +%s)")

if [[ -z "$RESPONSE" ]]; then
  echo "❌ Error: Empty response from SonarQube — is it running at $SONAR_HOST?"
  exit 1
fi

TOKEN=$(echo "$RESPONSE" | python3 -c "import json,sys; d=json.load(sys.stdin); print(d.get('token', 'ERROR: '+str(d)))")

if [[ "$TOKEN" == ERROR:* ]]; then
  echo "Failed to generate token: $TOKEN"
  exit 1
fi

echo "Token generated: ${TOKEN:0:10}..."

echo "Waiting for SonarQube..."
until curl -s "$SONAR_HOST/api/system/status" | grep -q '"UP"'; do
  sleep 2
done
echo "SonarQube is ready!"

echo "Building Java test classes..."
"$PROJECT_DIR/backend-java/gradlew" -p "$PROJECT_DIR/backend-java" testClasses

echo "Installing sonar-scanner in frontend..."
cd "$FRONTEND_DIR"
npm install --save-dev sonar-scanner --silent 2>/dev/null

echo "Running SonarQube scan..."
npx sonar-scanner \
  -Dsonar.projectBaseDir="$PROJECT_DIR" \
  -Dsonar.host.url="$SONAR_HOST" \
  -Dsonar.token="$TOKEN" \
  -Dsonar.projectKey="$PROJECT_KEY" \
  "$@"

echo "Scan complete!"