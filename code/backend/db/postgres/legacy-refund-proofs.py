"""Inventory, copy and verify existing refund proofs using psql and an offline origin export."""
import argparse
import base64
import csv
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import subprocess
import sys


INVENTORY = """
WITH snapshots AS (
    SELECT s.info FROM reservation_audit_logs a
    CROSS JOIN LATERAL (VALUES(a.old_value_json),(a.new_value_json),(a.detail_json)) s(info)
    WHERE jsonb_typeof(s.info) = 'object' AND s.info ?| ARRAY['proofAssetId','proofUrl','proofImageUrl']
), links AS (
    SELECT COALESCE(NULLIF(info->>'proofAssetId',''),'') AS asset_id,
           COALESCE(info->>'proofUrl',info->>'proofImageUrl') AS url FROM snapshots
), audited AS (
    SELECT m.id FROM links l LEFT JOIN media_assets m ON m.purpose='REFUND_PROOFS' AND
      (m.id::text=l.asset_id OR (l.asset_id='' AND (m.url=l.url OR '/api/refund-proofs/'||m.id=l.url)))
), obligations AS (
    SELECT id FROM audited
    UNION SELECT proof_asset_id FROM payment_refunds WHERE proof_asset_id IS NOT NULL
), assets AS (
    SELECT m.id,m.object_key AS key,m.file_size AS size,m.content_type AS mime,m.status,
        encode(sha256(convert_to(m.url,'UTF8')),'hex') AS url_hash,
        CASE WHEN m.object_key LIKE 'private-receipt/%' THEN octet_length(p.content) END AS private_size
    FROM media_assets m LEFT JOIN refund_proof_content p ON p.object_key=m.object_key
    WHERE m.purpose='REFUND_PROOFS' AND m.status <> 'DELETED'
)
SELECT json_build_object('database',current_database(),
    'assets',coalesce((SELECT json_agg(assets ORDER BY id) FROM assets),'[]'::json),
    'unresolved', (SELECT count(*) FROM obligations o WHERE NOT EXISTS (
        SELECT 1 FROM assets m WHERE m.id=o.id AND m.status='ACTIVE')));
"""

COPY_ONE = """
BEGIN;
SET LOCAL lock_timeout='10s';
CREATE TEMP TABLE proof_input(id bigint, oldkey text, newkey text, size bigint, mime text,
                             url_hash text, sha text, body text) ON COMMIT DROP;
COPY proof_input FROM STDIN WITH (FORMAT csv);
"""
ACTIVATE = r"""
DO $copy$
DECLARE i proof_input%ROWTYPE; a media_assets%ROWTYPE;
BEGIN
  SELECT * INTO STRICT i FROM proof_input;
  SELECT * INTO STRICT a FROM media_assets WHERE id=i.id FOR UPDATE;
  IF a.purpose <> 'REFUND_PROOFS' OR a.status='DELETED' OR a.object_key NOT IN (i.oldkey,i.newkey)
     OR a.file_size<>i.size OR a.content_type<>i.mime OR encode(sha256(convert_to(a.url,'UTF8')),'hex')<>i.url_hash
     OR i.newkey <> 'private-receipt/legacy-'||i.id THEN RAISE EXCEPTION 'asset changed'; END IF;
  INSERT INTO refund_proof_content(object_key,content) VALUES(i.newkey,decode(i.body,'base64'))
      ON CONFLICT(object_key) DO NOTHING;
  IF NOT EXISTS (SELECT 1 FROM refund_proof_content WHERE object_key=i.newkey
                 AND octet_length(content)=i.size AND encode(sha256(content),'hex')=i.sha)
     THEN RAISE EXCEPTION 'private digest mismatch'; END IF;
  UPDATE media_assets SET object_key=i.newkey,version=version+1 WHERE id=i.id AND object_key=i.oldkey;
END $copy$;
COMMIT;
"""


def query(args, sql):
    # COPY data is sent via stdin. No receipt bytes, keys, credentials or URLs in argv/output.
    proc = subprocess.run([args.psql, '-X', '-w', '-qAt', '-v', 'ON_ERROR_STOP=1', '-d', args.database],
                          input=sql, capture_output=True, encoding='utf8',
                          env={**os.environ,'PGCLIENTENCODING':'UTF8','PGAPPNAME':'legacy-refund-proofs'})
    if proc.returncode:
        raise ValueError('PostgreSQL rejected the operation. Verify the connection, schema, permissions and asset metadata.')
    return proc.stdout.strip()


def origin_file(directory, asset):
    key = PurePosixPath(asset['key'])
    if key.is_absolute() or '..' in key.parts or '\\' in asset['key'] or ':' in asset['key'] or 'refund_proofs' not in key.parts[:-1]:
        raise ValueError(f"Unexpected origin key for asset {asset['id']}")
    extensions = {'image/png':['.png'],'image/jpeg':['.jpg','.jpeg'],'image/webp':['.webp'],'application/pdf':['.pdf']}
    if asset['mime'] not in extensions:
        raise ValueError(f"Unsupported legacy type at asset {asset['id']}")
    base = directory.resolve(strict=True)
    path = base.joinpath(*key.parts)
    candidates = [path] if key.suffix else [path]+[path.with_suffix(e) for e in extensions[asset['mime']]]
    valid = [p.resolve(strict=True) for p in candidates if p.is_file()]
    if len(valid)!=1 or not valid[0].is_relative_to(base) or valid[0].stat().st_size != asset['size'] or asset['size'] <= 0:
        raise ValueError(f"Missing, ambiguous or different-size origin file for asset {asset['id']}")
    return valid[0]


def digest(file):
    with file.open('rb') as stream:
        return hashlib.file_digest(stream,'sha256').hexdigest()


def check_inventory(state):
    if state['unresolved']:
        raise ValueError(f"{state['unresolved']} current/historical references need review before cutover")
    if any(a['private_size'] != a['size'] for a in state['assets'] if a['key'].startswith('private-receipt/')):
        raise ValueError('Private receipt missing or size differs; restore a trusted backup before cutover')


def verify(args, plan):
    state = json.loads(query(args, INVENTORY))
    check_inventory(state)
    if any(not a['key'].startswith('private-receipt/') for a in state['assets']):
        raise ValueError('Legacy objects still remain. Review the inventory before restricting origin access.')
    result = json.loads(query(args, """
        SELECT coalesce(json_object_agg(m.id, encode(sha256(p.content),'hex')),'{}'::json)
        FROM media_assets m JOIN refund_proof_content p ON p.object_key=m.object_key
        WHERE m.purpose='REFUND_PROOFS' AND m.status<>'DELETED' AND m.object_key='private-receipt/legacy-'||m.id
        """))
    media = {a['id']:a for a in state['assets']}
    if set(result) != {str(a['id']) for a in plan['assets']}:
        raise ValueError('Manifest does not cover every retained legacy import. Use the complete original manifest.')
    if any(result.get(str(a['id'])) != a['sha256'] or a['id'] not in media
           or any(media[a['id']][k] != a[k] for k in ('size','mime','url_hash')) for a in plan['assets']):
        raise ValueError('Private bytes differ from the signed-off manifest or an asset is missing')
    print(f"Verified {len(plan['assets'])} origin digests; {len(state['assets'])} available media rows. Origin/CDN access requires a separate check.")


def run(args):
    state = json.loads(query(args, INVENTORY))
    legacy = [a for a in state['assets'] if not a['key'].startswith('private-receipt/')]
    print(f"Legacy assets: {len(legacy)}; private assets: {len(state['assets'])-len(legacy)}; unresolved references: {state['unresolved']}")
    check_inventory(state)
    if args.mode=='inventory':
        return
    if not args.manifest or (args.mode!='verify' and not args.archive):
        raise ValueError('Provide --manifest and, for plan/copy, --archive')
    if args.mode=='plan':
        imported = {a['id'] for a in state['assets'] if a['key'].startswith('private-receipt/legacy-')}
        previous = {}
        if args.prior_manifest:
            prior = json.loads(args.prior_manifest.read_text(encoding='utf8'))
            if prior.get('version')!=1 or prior.get('database')!=state['database']:
                raise ValueError('Prior manifest is for a different database or format')
            previous = {a['id']:a for a in prior['assets']}
        if imported - previous.keys():
            raise ValueError('Already imported assets exist. Resume the original manifest or provide --prior-manifest.')
        for a in legacy:
            a['sha256']=digest(origin_file(args.archive,a))
            if a['id'] in previous and previous[a['id']] != a:
                raise ValueError(f"Source differs from prior manifest for asset {a['id']}")
            previous[a['id']] = a
        plan={'version':1,'database':state['database'],'assets':[previous[k] for k in sorted(previous)]}
        with os.fdopen(os.open(args.manifest,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'w',encoding='utf8') as f:
            json.dump(plan,f,indent=2)
        print(f"Prepared {len(plan['assets'])} entries in the private manifest. No database writes.")
        return
    plan=json.loads(args.manifest.read_text(encoding='utf8'))
    if plan.get('version')!=1 or (args.mode=='copy' and plan.get('database')!=state['database']):
        raise ValueError('Manifest is for a different database or format')
    if args.mode=='copy':
        planned_ids={a['id'] for a in plan['assets']}
        if any(a['id'] not in planned_ids for a in legacy):
            raise ValueError('New legacy rows appeared. Inventory and plan again.')
        for a in plan['assets']:
            content=origin_file(args.archive,a).read_bytes()
            if len(content)!=a['size'] or hashlib.sha256(content).hexdigest()!=a['sha256']:
                raise ValueError(f"Origin digest differs for asset {a['id']}")
            record=io.StringIO()
            csv.writer(record,lineterminator='\n').writerow([a['id'],a['key'],f"private-receipt/legacy-{a['id']}",
                a['size'],a['mime'],a['url_hash'],a['sha256'],base64.b64encode(content).decode('ascii')])
            try:
                query(args,COPY_ONE+record.getvalue()+"\\.\n"+ACTIVATE)
            except ValueError as err:
                raise ValueError(f"Copy stopped at asset {a['id']}; earlier verified copies can be safely retried") from err
    verify(args,plan)


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode',choices=['inventory','plan','copy','verify'])
    parser.add_argument('--database',required=True,help='Database name. Use PGHOST/PGPORT/PGUSER and a protected password file or service.')
    parser.add_argument('--psql',default='psql')
    parser.add_argument('--archive',type=Path,help='Stable, trusted provider export preserving original object keys')
    parser.add_argument('--manifest',type=Path,help='Path within the restricted backup directory')
    parser.add_argument('--prior-manifest',type=Path,help='For plan only: retain signed-off digests when extending an existing batch')
    opts=parser.parse_args()
    if not opts.database.replace('_','').replace('-','').isalnum():
        parser.error('--database must be a database name')
    try:
        run(opts)
    except (ValueError,OSError,KeyError) as error:
        # Exceptions from paths/JSON can contain private origin identifiers.
        print(str(error) if type(error) is ValueError else 'Invalid or unreadable archive, manifest or client.', file=sys.stderr)
        sys.exit(1)
