<?php
declare(strict_types=1);

$docRoot = realpath($_SERVER['DOCUMENT_ROOT'] ?? getcwd());
$rawPath = parse_url($_SERVER['REQUEST_URI'] ?? '/', PHP_URL_PATH);
$path = is_string($rawPath) ? rawurldecode($rawPath) : '/';

if ($docRoot === false || str_contains($path, "\0") || preg_match('#(^|/)\.\.(/|$)#', $path)) {
    http_response_code(403);
    header('Content-Type: text/plain; charset=utf-8');
    exit("403 Forbidden\nAccess outside document root is denied.");
}

$baseName = basename($path);
if ($baseName !== '' && str_starts_with($baseName, '.')) {
    http_response_code(403);
    header('Content-Type: text/plain; charset=utf-8');
    exit("403 Forbidden\nAccess to hidden files is denied.");
}

$relative = ltrim($path, '/');
$target = $relative === '' ? $docRoot : realpath($docRoot . DIRECTORY_SEPARATOR . $relative);

if ($target !== false) {
    if ($target !== $docRoot && !str_starts_with($target, $docRoot . DIRECTORY_SEPARATOR)) {
        http_response_code(403);
        header('Content-Type: text/plain; charset=utf-8');
        exit("403 Forbidden\nInvalid path.");
    }

    if (is_file($target)) {
        return false;
    }

    if (is_dir($target)) {
        $indexFile = $target . DIRECTORY_SEPARATOR . 'index.php';
        if (is_file($indexFile)) {
            $_SERVER['SCRIPT_FILENAME'] = $indexFile;
            $_SERVER['SCRIPT_NAME'] = rtrim($path, '/') . '/index.php';
            require $indexFile;
            return true;
        }
    }
}

http_response_code(404);
header('Content-Type: text/plain; charset=utf-8');
echo "404 Not Found\n";
echo "Requested path: " . $path . "\n";
echo "The requested file or index.php does not exist in the selected root directory.";
