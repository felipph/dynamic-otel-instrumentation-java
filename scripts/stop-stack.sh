#!/bin/bash
# ============================================================================
# Script para parar a stack completa
# ============================================================================

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

echo "=========================================="
echo "  Parando Dynamic OTel Stack"
echo "=========================================="
echo ""

cd "$ROOT_DIR"

echo "Parando containers..."
docker compose -f docker/docker-compose.yml down

if [ -t 0 ]; then
    read -p "Deseja remover os volumes? [y/N] " -n 1 -r
    echo
    if [[ ${REPLY:-} =~ ^[Yy]$ ]]; then
        echo "Removendo volumes..."
        docker compose -f docker/docker-compose.yml down -v
        echo "Volumes removidos."
    fi
fi

echo ""
echo "=========================================="
echo "  Stack parada com sucesso!"
echo "=========================================="
