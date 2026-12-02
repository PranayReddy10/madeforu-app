<?php
/**
 * DigitalOcean Spaces (S3-compatible) without an SDK.
 *
 * Only what the photo library needs: list a bucket, look at one object,
 * delete, set an object's ACL, set the bucket's CORS rules, and make
 * pre-signed links — a GET link the apps show a photo or play a video
 * from, and a PUT link the apps upload straight to Spaces with. Uploads
 * never pass through this server, so a 500 MB video is not limited by
 * Hostinger's upload size or its 30-second request limit.
 *
 * Signing is AWS Signature Version 4, which Spaces implements as-is.
 * The keys come from the Photo library page on the website (app_settings
 * spaces_*); the secret never leaves this server.
 */
declare(strict_types=1);

/** Settings, or null when the library is not set up yet. */
function spaces_config(mysqli $conn): ?array {
    $want = ['spaces_endpoint', 'spaces_bucket', 'spaces_key', 'spaces_secret', 'spaces_root', 'spaces_cdn'];
    $vals = array_fill_keys($want, '');
    try {
        $in = "'" . implode("','", $want) . "'";
        $res = $conn->query("SELECT skey, sval FROM app_settings WHERE skey IN ($in)");
        while ($res && ($r = $res->fetch_assoc())) $vals[$r['skey']] = (string)$r['sval'];
    } catch (mysqli_sql_exception $e) {
        return null;
    }
    $endpoint = strtolower(trim($vals['spaces_endpoint']));
    $endpoint = preg_replace('~^https?://~', '', $endpoint);
    $endpoint = rtrim($endpoint, '/');
    $bucket = trim($vals['spaces_bucket']);
    if ($endpoint === '' || $bucket === '' || $vals['spaces_key'] === '' || $vals['spaces_secret'] === '') return null;
    // sgp1.digitaloceanspaces.com → region sgp1; anything else signs as us-east-1.
    $region = preg_match('/^([a-z0-9-]+)\.digitaloceanspaces\.com$/', $endpoint, $m) ? $m[1] : 'us-east-1';
    $scheme = (str_starts_with($endpoint, 'localhost') || str_starts_with($endpoint, '127.0.0.1')) ? 'http' : 'https';
    return [
        'endpoint' => $endpoint,
        'region'   => $region,
        'bucket'   => $bucket,
        'key'      => trim($vals['spaces_key']),
        'secret'   => trim($vals['spaces_secret']),
        'root'     => spaces_clean_root($vals['spaces_root']),
        'cdn'      => rtrim(trim($vals['spaces_cdn']), '/'),
        'scheme'   => $scheme,
        // Path style for a local test server (no bucket sub-domain there).
        'path_style' => $scheme === 'http',
    ];
}

/** "Team photos" → "Team photos/"; "" stays "" (the whole bucket). */
function spaces_clean_root(string $root): string {
    $root = trim(str_replace('\\', '/', $root), " /");
    $root = preg_replace('~/+~', '/', $root);
    return $root === '' ? '' : $root . '/';
}

/** The host an object lives on, and the path to it, for this bucket. */
function spaces_host_path(array $cfg, string $key): array {
    $enc = implode('/', array_map('rawurlencode', explode('/', $key)));
    if ($cfg['path_style']) {
        return [$cfg['endpoint'], '/' . rawurlencode($cfg['bucket']) . '/' . $enc];
    }
    return [$cfg['bucket'] . '.' . $cfg['endpoint'], '/' . $enc];
}

function spaces_canonical_query(array $q): string {
    ksort($q, SORT_STRING);
    $parts = [];
    foreach ($q as $k => $v) $parts[] = rawurlencode((string)$k) . '=' . rawurlencode((string)$v);
    return implode('&', $parts);
}

function spaces_signing_key(array $cfg, string $date): string {
    $k = hash_hmac('sha256', $date, 'AWS4' . $cfg['secret'], true);
    $k = hash_hmac('sha256', $cfg['region'], $k, true);
    $k = hash_hmac('sha256', 's3', $k, true);
    return hash_hmac('sha256', 'aws4_request', $k, true);
}

/**
 * A pre-signed link. $time is the signing moment; links made in the same
 * window are byte-identical, so a phone's image cache keeps working
 * instead of reloading every photo on every visit.
 */
function spaces_presign(array $cfg, string $method, string $key, int $expires, array $query = [], ?int $time = null): string {
    $time = $time ?? time();
    $amzDate = gmdate('Ymd\THis\Z', $time);
    $date = gmdate('Ymd', $time);
    [$host, $path] = spaces_host_path($cfg, $key);
    $scope = "$date/{$cfg['region']}/s3/aws4_request";
    $q = $query + [
        'X-Amz-Algorithm'     => 'AWS4-HMAC-SHA256',
        'X-Amz-Credential'    => $cfg['key'] . '/' . $scope,
        'X-Amz-Date'          => $amzDate,
        'X-Amz-Expires'       => (string)$expires,
        'X-Amz-SignedHeaders' => 'host',
    ];
    $cq = spaces_canonical_query($q);
    $canonical = "$method\n$path\n$cq\nhost:$host\n\nhost\nUNSIGNED-PAYLOAD";
    $toSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" . hash('sha256', $canonical);
    $sig = hash_hmac('sha256', $toSign, spaces_signing_key($cfg, $date));
    return $cfg['scheme'] . '://' . $host . $path . '?' . $cq . '&X-Amz-Signature=' . $sig;
}

/**
 * A signed request. Returns [status, headers (lower-case names), body].
 * Throws only when Spaces cannot be reached at all.
 */
function spaces_request(array $cfg, string $method, string $key, array $query = [], array $headers = [], string $body = ''): array {
    $time = time();
    $amzDate = gmdate('Ymd\THis\Z', $time);
    $date = gmdate('Ymd', $time);
    [$host, $path] = spaces_host_path($cfg, $key);
    $payloadHash = hash('sha256', $body);
    $all = ['host' => $host, 'x-amz-content-sha256' => $payloadHash, 'x-amz-date' => $amzDate];
    foreach ($headers as $k => $v) $all[strtolower($k)] = trim((string)$v);
    ksort($all, SORT_STRING);
    $canonHeaders = '';
    foreach ($all as $k => $v) $canonHeaders .= $k . ':' . $v . "\n";
    $signed = implode(';', array_keys($all));
    $cq = spaces_canonical_query($query);
    $scope = "$date/{$cfg['region']}/s3/aws4_request";
    $canonical = "$method\n$path\n$cq\n$canonHeaders\n$signed\n$payloadHash";
    $toSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" . hash('sha256', $canonical);
    $sig = hash_hmac('sha256', $toSign, spaces_signing_key($cfg, $date));

    $send = [];
    foreach ($all as $k => $v) if ($k !== 'host') $send[] = $k . ': ' . $v;
    $send[] = 'Authorization: AWS4-HMAC-SHA256 Credential=' . $cfg['key'] . '/' . $scope
            . ', SignedHeaders=' . $signed . ', Signature=' . $sig;

    $url = $cfg['scheme'] . '://' . $host . $path . ($cq !== '' ? '?' . $cq : '');
    $respHeaders = [];
    $ch = curl_init($url);
    curl_setopt_array($ch, [
        CURLOPT_CUSTOMREQUEST  => $method,
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_HTTPHEADER     => array_merge($send, ['Expect:']),
        CURLOPT_CONNECTTIMEOUT => 8,
        CURLOPT_TIMEOUT        => 25,
        CURLOPT_IPRESOLVE      => CURL_IPRESOLVE_V4,
        CURLOPT_HEADERFUNCTION => function ($ch, $line) use (&$respHeaders) {
            $p = strpos($line, ':');
            if ($p !== false) $respHeaders[strtolower(trim(substr($line, 0, $p)))] = trim(substr($line, $p + 1));
            return strlen($line);
        },
    ]);
    if ($method === 'HEAD') curl_setopt($ch, CURLOPT_NOBODY, true);
    if ($body !== '' || in_array($method, ['PUT', 'POST'], true)) curl_setopt($ch, CURLOPT_POSTFIELDS, $body);
    $out = curl_exec($ch);
    $status = (int)curl_getinfo($ch, CURLINFO_HTTP_CODE);
    $err = curl_error($ch);
    curl_close($ch);
    if ($out === false) throw new Exception('Could not reach Spaces (' . $cfg['endpoint'] . '): ' . $err);
    return [$status, $respHeaders, (string)$out];
}

/** Spaces' own words for a failed call: "AccessDenied", "NoSuchBucket"… */
function spaces_error(int $status, string $body): string {
    if (preg_match('~<Code>([^<]+)</Code>~', $body, $m)) {
        $code = $m[1];
        $hint = [
            'InvalidAccessKeyId'    => 'the access key is wrong',
            'SignatureDoesNotMatch' => 'the secret key is wrong',
            'AccessDenied'          => 'this key is not allowed to do that',
            'NoSuchBucket'          => 'there is no Space with that name in this region',
        ][$code] ?? '';
        return $code . ($hint ? ' — ' . $hint : '') . ' (HTTP ' . $status . ')';
    }
    return 'HTTP ' . $status;
}

/**
 * One page of the bucket under $prefix. Returns
 * ['items' => [[key, size, modified (unix)]...], 'next' => token|null].
 */
function spaces_list(array $cfg, string $prefix, ?string $token = null, int $max = 1000): array {
    $q = ['list-type' => '2', 'max-keys' => (string)$max];
    if ($prefix !== '') $q['prefix'] = $prefix;
    if ($token) $q['continuation-token'] = $token;
    [$status, , $body] = spaces_request($cfg, 'GET', '', $q);
    if ($status !== 200) throw new Exception('Listing the Space failed: ' . spaces_error($status, $body));
    $xml = @simplexml_load_string($body);
    if ($xml === false) throw new Exception('Spaces sent a listing that could not be read.');
    $items = [];
    foreach ($xml->Contents as $c) {
        $items[] = [
            'key'      => (string)$c->Key,
            'size'     => (int)(string)$c->Size,
            'modified' => (int)strtotime((string)$c->LastModified),
        ];
    }
    $truncated = strtolower((string)$xml->IsTruncated) === 'true';
    $next = $truncated ? (string)$xml->NextContinuationToken : null;
    return ['items' => $items, 'next' => $next ?: null];
}

/** Size, type and time of one object, or null if it is not there. */
function spaces_head(array $cfg, string $key): ?array {
    [$status, $h] = spaces_request($cfg, 'HEAD', $key);
    if ($status === 404) return null;
    if ($status !== 200) throw new Exception('Checking the upload failed: HTTP ' . $status);
    return [
        'size'     => (int)($h['content-length'] ?? 0),
        'type'     => (string)($h['content-type'] ?? ''),
        'modified' => isset($h['last-modified']) ? (int)strtotime($h['last-modified']) : time(),
    ];
}

function spaces_delete(array $cfg, string $key): void {
    [$status, , $body] = spaces_request($cfg, 'DELETE', $key);
    if ($status !== 204 && $status !== 200 && $status !== 404) {
        throw new Exception('Deleting from Spaces failed: ' . spaces_error($status, $body));
    }
}

/** A small object written by the server itself (a folder marker). */
function spaces_put(array $cfg, string $key, string $body = '', string $type = 'application/octet-stream'): void {
    [$status, , $resp] = spaces_request($cfg, 'PUT', $key, [], ['content-type' => $type], $body);
    if ($status !== 200) throw new Exception('Writing to Spaces failed: ' . spaces_error($status, $resp));
}

/** 'private' or 'public-read'. */
function spaces_set_acl(array $cfg, string $key, string $acl): bool {
    [$status] = spaces_request($cfg, 'PUT', $key, ['acl' => ''], ['x-amz-acl' => $acl]);
    return $status === 200;
}

/**
 * Let the web app upload straight to the Space: browsers refuse a
 * cross-site PUT unless the bucket says this site may. The Android app
 * does not need this.
 */
function spaces_allow_origin(array $cfg, array $origins): void {
    $rules = '';
    foreach ($origins as $o) {
        $rules .= '<CORSRule><AllowedOrigin>' . htmlspecialchars($o, ENT_XML1) . '</AllowedOrigin>'
                . '<AllowedMethod>GET</AllowedMethod><AllowedMethod>PUT</AllowedMethod><AllowedMethod>HEAD</AllowedMethod>'
                . '<AllowedHeader>*</AllowedHeader><ExposeHeader>ETag</ExposeHeader>'
                . '<MaxAgeSeconds>3600</MaxAgeSeconds></CORSRule>';
    }
    $xml = '<?xml version="1.0" encoding="UTF-8"?><CORSConfiguration>' . $rules . '</CORSConfiguration>';
    [$status, , $body] = spaces_request($cfg, 'PUT', '', ['cors' => ''],
        ['content-md5' => base64_encode(md5($xml, true)), 'content-type' => 'application/xml'], $xml);
    if ($status !== 200) throw new Exception('Setting the upload permission failed: ' . spaces_error($status, $body));
}

/** The folders at the top of the Space ("chatter/", "friendsmedia/", …), for choosing the library's folder. */
function spaces_top_folders(array $cfg): array {
    [$status, , $body] = spaces_request($cfg, 'GET', '', ['list-type' => '2', 'delimiter' => '/', 'max-keys' => '1000']);
    if ($status !== 200) throw new Exception('Listing the Space failed: ' . spaces_error($status, $body));
    $xml = @simplexml_load_string($body);
    $out = [];
    if ($xml !== false) foreach ($xml->CommonPrefixes as $p) {
        $f = (string)$p->Prefix;
        if ($f !== '' && $f[0] !== '.') $out[] = $f;   // not the app's own .thumbs
    }
    sort($out, SORT_NATURAL | SORT_FLAG_CASE);
    return $out;
}
