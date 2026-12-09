"""Lurk fork: point patches-bundle.json at a new release and prepend its changelog entry.

Usage: bundle_json.py VERSION TAG OWNER/REPO "Changelog line"
Writes valid JSON (newlines escaped) and fails if the result does not parse.
"""
import json
import sys

PREFIX = 'Lurk-compatible fork of ryykitty/twitch-patched'


def main():
    version, tag, repo, notes = sys.argv[1:5]
    with open('patches-bundle.json', encoding='utf-8') as file:
        data = json.load(file)
    base = version.rsplit('-lurk.', 1)[0]
    head, _, rest = data['description'].partition('\n\n')
    if head.startswith(PREFIX):
        head = '%s %s.' % (PREFIX, base)
    entry = '### Changes in %s\n* %s' % (version, notes)
    data['description'] = head + '\n\n' + entry + ('\n\n' + rest if rest else '')
    data['version'] = version
    data['download_url'] = 'https://github.com/%s/releases/download/%s/patches-%s.mpp' % (repo, tag, version)
    with open('patches-bundle.json', 'w', encoding='utf-8', newline='\n') as file:
        file.write(json.dumps(data, indent=2, ensure_ascii=False) + '\n')
    with open('patches-bundle.json', encoding='utf-8') as file:
        json.load(file)


if __name__ == '__main__':
    main()
