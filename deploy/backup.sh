#!/usr/bin/env bash
# Daily PostgreSQL backup on the Lightsail server. Keeps the last 7 dumps.
# Install once:  (crontab -l 2>/dev/null; echo "30 4 * * * /opt/soriot/backup.sh") | crontab -
set -euo pipefail
cd /opt/soriot
mkdir -p backups
docker compose -f docker-compose.prod.yml exec -T db pg_dump -U soriot -d soriot | gzip > "backups/soriot-$(date +%F).sql.gz"
ls -1t backups/soriot-*.sql.gz | tail -n +8 | xargs -r rm --
echo "backup ok: $(ls -1t backups | head -1)"
