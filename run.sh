#!/bin/bash

set -e

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND="$ROOT/backend"
FRONTEND="$ROOT/frontend"

export APP_TIMETABLE_MAX_GENERATION_MS="${APP_TIMETABLE_MAX_GENERATION_MS:-180000}"

if [ ! -f "$BACKEND/mvnw" ]; then
    echo "[ERROR] backend/mvnw not found."
    exit 1
fi

if [ ! -f "$FRONTEND/package.json" ]; then
    echo "[ERROR] frontend/package.json not found."
    exit 1
fi

if ! command -v npm >/dev/null 2>&1; then
    echo "[ERROR] npm is not installed or not in PATH."
    exit 1
fi

echo "Starting backend..."
echo "APP_TIMETABLE_MAX_GENERATION_MS=$APP_TIMETABLE_MAX_GENERATION_MS"

(
    cd "$BACKEND"
    ./mvnw spring-boot:run
) &

BACKEND_PID=$!

echo "Starting frontend..."

(
    cd "$FRONTEND"
    npm install
    npm run dev
) &

FRONTEND_PID=$!

echo
echo "Backend:  http://localhost:8081"
echo "Frontend: http://localhost:5173"
echo
echo "Press Ctrl+C to stop both servers."

trap 'kill $BACKEND_PID $FRONTEND_PID 2>/dev/null' SIGINT SIGTERM

wait

