"""Read-only production preflight. Outputs check names and outcomes, never configuration values."""
import argparse
import base64
import binascii
import ipaddress
import json
import os
import re
from pathlib import Path
from urllib.parse import urlsplit


def https_origin(value):
    try:
        url = urlsplit(value)
        host = url.hostname or ''
        if url.scheme != 'https' or not host or url.username is not None or url.password is not None:
            return False
        if url.query or url.fragment or url.path not in ('','/') or url.port==0:
            return False
        try:
            return ipaddress.ip_address(host).is_global
        except ValueError:
            labels = host.rstrip('.').split('.')
            if len(labels)<2 or labels[-1] in ('localhost','invalid','example','test'):
                return False
            return all(re.fullmatch(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?',label) for label in labels)
    except ValueError:
        return False


def inspect(env, component):
    results = {}
    def check(name, condition, failure='missing_or_invalid'):
        results[name] = 'ok' if condition else failure
    def present(name):
        return bool(env.get(name,'').strip())
    if component=='frontend':
        check('BACKEND_INTERNAL_URL',https_origin(env.get('BACKEND_INTERNAL_URL','')))
        exposed = any(present(k) and re.search(r'SECRET|PASSWORD|TOKEN|(?:API|ACCESS|REFRESH|PRIVATE|ENCRYPTION)_KEY(?:_|$)',k)
                      for k in env if k.startswith('NEXT_PUBLIC_'))
        check('client_secret_exposure', not exposed)
        return results
    check('SPRING_PROFILES_ACTIVE','prod' in (p.strip() for p in env.get('SPRING_PROFILES_ACTIVE','').split(',')))
    check('FRONTEND_BASE_URL',https_origin(env.get('FRONTEND_BASE_URL','')))
    check('BACKEND_BASE_URL',https_origin(env.get('BACKEND_BASE_URL','')))
    origins=[o.strip().rstrip('/') for o in env.get('CORS_ALLOWED_ORIGINS','').split(',') if o.strip()]
    check('CORS_ALLOWED_ORIGINS',bool(origins) and all(map(https_origin,origins)) and env.get('FRONTEND_BASE_URL','').rstrip('/') in origins)
    check('DATABASE_URL',env.get('DATABASE_URL','').startswith('jdbc:postgresql:'))
    for k in ('DATABASE_USERNAME','DATABASE_PASSWORD','JWT_ACCESS_KEY','JWT_REFRESH_KEY','HOTEL_NAME','HOTEL_ADDRESS',
              'HOTEL_PHONE','HOTEL_EMAIL','HOTEL_TAX_CODE','SEED_MEDIA_BASE_URL'):
        check(k,present(k))
    try:
        key = base64.b64decode(env.get('REFUND_DATA_ENCRYPTION_KEY',''),validate=True)
    except (ValueError,binascii.Error):
        key=b''
    check('REFUND_DATA_ENCRYPTION_KEY',len(key)==32)
    for key,expected in {'SPRING_FLYWAY_ENABLED':'true','SPRING_FLYWAY_VALIDATE_ON_MIGRATE':'true',
        'SPRING_FLYWAY_CLEAN_DISABLED':'true','SPRING_FLYWAY_BASELINE_ON_MIGRATE':'false','SPRING_JPA_HIBERNATE_DDL_AUTO':'validate',
        'APP_SEED_DEMO_USERS_ENABLED':'false','APP_SEED_DEMO_SCENARIOS_ENABLED':'false'}.items():
        check(key,env.get(key,expected).lower()==expected)
    provider=env.get('EMAIL_PROVIDER','sendgrid').lower()
    check('EMAIL_PROVIDER',provider in ('brevo','sendgrid'))
    sender=env.get('EMAIL_FROM_EMAIL') or env.get('VERIFICATION_SENDGRID_FROM_EMAIL','')
    check('transactional_sender',bool(re.fullmatch(r'[^\s<>@]+@[^\s<>@]+\.[^\s<>@]+',sender)))
    if provider=='brevo':
        check('BREVO_API_KEY',present('BREVO_API_KEY'))
        check('BREVO_WEBHOOK_SECRET',len(env.get('BREVO_WEBHOOK_SECRET',''))>=32,'callback_unverified')
    if provider=='sendgrid':
        check('VERIFICATION_SENDGRID_API_KEY',present('VERIFICATION_SENDGRID_API_KEY'))
    results['mail_transport']='provider_https'
    for group,keys in {'merchant_account':['MERCHANT_BANK_ACCOUNT_NUMBER','SEPAY_QR_BANK_ACCOUNT'],
        'qr_bank':['SEPAY_QR_BANK_CODE','MERCHANT_BANK_CODE'],'qr_account_holder':['SEPAY_QR_ACCOUNT_HOLDER','MERCHANT_BANK_ACCOUNT_NAME']}.items():
        check(group,any(map(present,keys)))
    qr_account = env.get('SEPAY_QR_BANK_ACCOUNT') or env.get('MERCHANT_BANK_ACCOUNT_NUMBER','')
    check('qr_account_format', bool(re.fullmatch('[A-Za-z0-9]{1,19}',qr_account)))
    merchant = env.get('MERCHANT_BANK_ACCOUNT_NUMBER') or qr_account
    if qr_account and merchant:
        results['qr_settlement_mapping'] = 'same_account' if qr_account.upper()==merchant.upper() else 'verify_virtual_account_mapping'
    configured_api = env.get('SEPAY_API_BASE_URL','https://userapi.sepay.vn/v2').rstrip('/')
    results['sepay_api_endpoint'] = 'ok' if configured_api=='https://userapi.sepay.vn/v2' else 'verify_custom_endpoint'
    hmac=present('SEPAY_WEBHOOK_HMAC_SECRET') or present('SEPAY_WEBHOOK_SECRET')
    api_key=present('SEPAY_WEBHOOK_API_KEY')
    check('sepay_webhook_auth',hmac or api_key)
    if hmac or api_key: results['sepay_effective_webhook_mode']='api_key' if api_key else 'hmac'
    polling = env.get('SEPAY_RECONCILIATION_ENABLED','false').strip().lower()
    if polling == 'false':
        results['SEPAY_RECONCILIATION_ENABLED'] = 'disabled'
        results['SEPAY_API_ACCESS_TOKEN'] = 'not_required'
    else:
        check('SEPAY_RECONCILIATION_ENABLED', polling == 'true')
        check('SEPAY_API_ACCESS_TOKEN',present('SEPAY_API_ACCESS_TOKEN'))
    check('SEPAY_API_BANK_ACCOUNT_ID',present('SEPAY_API_BANK_ACCOUNT_ID'),'optional_unfiltered')
    storage=env.get('APP_UPLOAD_STORAGE','cloudinary').lower()
    check('APP_UPLOAD_STORAGE',storage in ('local','cloudinary','s3'))
    if storage=='cloudinary':
        for k in ('CLOUDINARY_API_KEY','CLOUDINARY_API_SECRET','CLOUDINARY_CLOUD_NAME'):check(k,present(k))
    if storage=='s3':
        for k in ('APP_UPLOAD_S3_BUCKET','APP_UPLOAD_BASE_URL'):check(k,present(k))
    if storage=='local':
        check('APP_UPLOAD_BASE_URL',present('APP_UPLOAD_BASE_URL'))
        results['local_upload_volume']='verify_persistent_volume'
    return results


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--env-file',type=Path,help='Inspect a dotenv file in isolation instead of process variables')
    parser.add_argument('--component',choices=['backend','frontend'],default='backend')
    args=parser.parse_args()
    if args.env_file:
        env={}
        for line in args.env_file.read_text(encoding='utf-8-sig').splitlines():
            name,sep,value=line.partition('=')
            if sep and re.fullmatch(r'[A-Z_][A-Z0-9_]*',name.strip()):
                value=value.strip()
                env[name.strip()]=value[1:-1] if value[:1] in ('"',"'") and value[-1:]==value[:1] else value
    else:
        env=os.environ
    findings=inspect(env,args.component)
    print(json.dumps(findings,indent=2))
    raise SystemExit(2 if any(v in ('missing_or_invalid','callback_unverified') for v in findings.values()) else 0)
