#!/bin/bash

# Build and run script for ORBIT application
# This script builds both backend JAR and frontend locally, then builds Docker images

set -e  # Exit on error

echo "========================================="
echo "ORBIT Docker Build & Run"
echo "========================================="
echo ""

# Check if Docker is installed
if ! command -v docker &> /dev/null; then
    echo "❌ Error: Docker is not installed"
    exit 1
fi

# Check for docker compose (prefer V2 over V1)
DOCKER_COMPOSE_CMD=""
if docker compose version &> /dev/null; then
    DOCKER_COMPOSE_CMD="docker compose"
    echo "✅ Using Docker Compose V2"
elif command -v docker-compose &> /dev/null; then
    DOCKER_COMPOSE_CMD="docker-compose"
    echo "✅ Using Docker Compose V1"
else
    echo "❌ Error: Docker Compose is not installed"
    exit 1
fi

# Check available disk space
AVAILABLE_SPACE=$(df -BG . | tail -1 | awk '{print $4}' | sed 's/G//')
if [ "$AVAILABLE_SPACE" -lt 5 ]; then
    echo "⚠️  WARNING: Low disk space (${AVAILABLE_SPACE}GB available)"
    echo "   Docker builds require at least 5GB of free space"
    echo "   Consider cleaning up: docker system prune -a"
    read -p "   Continue anyway? (y/N) " -n 1 -r
    echo
    if [[ ! $REPLY =~ ^[Yy]$ ]]; then
        exit 1
    fi
fi

# Navigate to project root
cd "$(dirname "$0")/.."
PROJECT_ROOT=$(pwd)

echo "📁 Project root: $PROJECT_ROOT"
echo ""

# Set JAVA_HOME if not already set
if [ -z "$JAVA_HOME" ]; then
    if [ -d "$HOME/opt/java/openjdk21/openjdk21" ]; then
        export JAVA_HOME="$HOME/opt/java/openjdk21/openjdk21"
        echo "   Using JAVA_HOME: $JAVA_HOME"
    fi
fi

# Step 1: Build backend JAR
echo "🔨 Step 1/3: Building backend JAR..."
cd "$PROJECT_ROOT/backend-java"

if [ ! -f "./gradlew" ]; then
    echo "❌ Error: gradlew not found in backend-java directory"
    exit 1
fi

# Make gradlew executable
chmod +x ./gradlew

# Build the JAR
echo "   Running: ./gradlew clean bootJar"
./gradlew clean bootJar

if [ ! -f "build/libs/"*.jar ]; then
    echo "❌ Error: JAR file not created"
    exit 1
fi

echo "✅ Backend JAR built successfully"
echo ""

# Step 2: Build frontend locally
echo "🔨 Step 2/3: Building frontend..."
cd "$PROJECT_ROOT/frontend"

if [ ! -d "node_modules" ]; then
    echo "   Installing frontend dependencies..."
    npm install --legacy-peer-deps
    echo "✅ Frontend dependencies installed"
fi

echo "   Building Angular application..."
npm run build

if [ ! -d "dist/orbit-ui" ]; then
    echo "❌ Error: Frontend build failed - dist/orbit-ui not found"
    exit 1
fi

echo "✅ Frontend built successfully"
echo ""

# Step 3: Create .env if it doesn't exist
echo "🔨 Step 3/3: Checking environment configuration..."
cd "$PROJECT_ROOT/docker"

if [ ! -f ".env" ]; then
    echo "   Creating .env from .env.example..."
    cp .env.example .env
    echo "✅ Created .env file"
    echo "   ⚠️  Please review and update .env with your configuration"
else
    echo "✅ .env file already exists"
fi

# The Orbit database password is required and must never be committed: generate a random one into
# the gitignored .env when it is missing or empty. An existing password is never changed (the
# database volume was initialised with it).
if ! grep -qE '^DB_PASSWORD=.+' .env; then
    if ! command -v openssl &> /dev/null; then
        echo "❌ Error: openssl is needed to generate DB_PASSWORD (or set it yourself in docker/.env)"
        exit 1
    fi
    GENERATED_DB_PASSWORD="$(openssl rand -hex 24)"
    if grep -qE '^DB_PASSWORD=' .env; then
        sed -i "s/^DB_PASSWORD=.*/DB_PASSWORD=${GENERATED_DB_PASSWORD}/" .env
    else
        printf '\nDB_PASSWORD=%s\n' "${GENERATED_DB_PASSWORD}" >> .env
    fi
    unset GENERATED_DB_PASSWORD
    echo "✅ Generated a random DB_PASSWORD in docker/.env (gitignored)"
fi
echo ""

# Step 4: Build and start Docker containers
echo "🐳 Building and starting Docker containers..."
echo ""

$DOCKER_COMPOSE_CMD -f docker-compose.yml build --no-cache
$DOCKER_COMPOSE_CMD -f docker-compose.yml up -d

echo ""
echo "========================================="
echo "✅ Build and deployment complete!"
echo "========================================="
echo ""
echo "Services:"
echo "  Frontend:  http://localhost:38081"
echo "  Backend:   http://localhost:38080/orbit"
echo "  Database:  orbit-db (PostgreSQL, not published)  docker exec -it orbit-db psql -U orbit orbit"
echo ""
echo "Useful commands:"
echo "  View logs:        $DOCKER_COMPOSE_CMD -f docker-compose.yml logs -f"
echo "  Stop services:    $DOCKER_COMPOSE_CMD -f docker-compose.yml down"
echo "  Restart services: $DOCKER_COMPOSE_CMD -f docker-compose.yml restart"
echo "  Reset database:   $DOCKER_COMPOSE_CMD -f docker-compose.yml down -v   (deletes ALL access tokens)"
echo "  Clean up space:   docker system prune -a"
echo ""
