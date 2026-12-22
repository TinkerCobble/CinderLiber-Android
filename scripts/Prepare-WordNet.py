"""Build the bundled lookup database from a pinned Open English Wordnet release."""

import argparse
from contextlib import closing
import gzip
import hashlib
from pathlib import Path
import re
import shutil
import sqlite3
import tempfile
import unicodedata
from urllib.request import urlopen
from xml.etree import ElementTree as ET


SOURCE = 'https://en-word.net/static/english-wordnet-2026.xml.gz'
SOURCE_SHA256 = '4be64823834af267cb311995bcd46fca7a64f1c7d5b5f21c3fd747f78b861c5c'
OUTPUT = Path(__file__).resolve().parents[1] / 'app/build/generated/wordnet/assets/wordnet-2026.db'


def normalize(text):
    text = unicodedata.normalize('NFKC', text).lower().replace('’', "'")
    text = re.sub(r'^[\W_]+|[\W_]+$', '', text)
    return ' '.join(text.split())


def make_database(source, output):
    with gzip.open(source) as data:
        lexicon = ET.parse(data).getroot().find('Lexicon')
    if lexicon is None or lexicon.get('version') != '2026' or lexicon.get('id') != 'oewn':
        raise ValueError('Invalid Open English Wordnet edition')

    with closing(sqlite3.connect(output)) as db, db:
        db.executescript('''
            CREATE TABLE entry (id INTEGER PRIMARY KEY, lemma TEXT NOT NULL, pos TEXT NOT NULL);
            CREATE TABLE gloss (id INTEGER PRIMARY KEY, definition TEXT NOT NULL);
            CREATE TABLE sense (entry_id INTEGER, rank INTEGER, gloss_id INTEGER,
                                PRIMARY KEY (entry_id, rank)) WITHOUT ROWID;
            CREATE TABLE term (form TEXT, priority INTEGER, entry_id INTEGER,
                               PRIMARY KEY (form, priority, entry_id)) WITHOUT ROWID;
        ''')
        glosses = {}
        for synset in lexicon.findall('Synset'):
            definitions = [' '.join(''.join(node.itertext()).split()) for node in synset.findall('Definition')]
            definition = '\n'.join(text for text in definitions if text)
            if definition:
                glosses[synset.get('id')] = db.execute('INSERT INTO gloss(definition) VALUES (?)', (definition,)).lastrowid

        for entry in lexicon.findall('LexicalEntry'):
            lemma = entry.find('Lemma')
            written = lemma.get('writtenForm')
            key = normalize(written)
            gloss_ids = [glosses[sense.get('synset')] for sense in entry.findall('Sense') if sense.get('synset') in glosses]
            if not key or not gloss_ids:
                continue
            entry_id = db.execute('INSERT INTO entry(lemma,pos) VALUES (?,?)', (written, lemma.get('partOfSpeech'))).lastrowid
            db.executemany('INSERT INTO sense VALUES (?,?,?)',
                           ((entry_id, rank, gloss_id) for rank, gloss_id in enumerate(gloss_ids)))
            forms = {normalize(form.get('writtenForm')) for form in entry.findall('Form')} - {key, ''}
            db.executemany('INSERT INTO term VALUES (?,?,?)', [(key, 0, entry_id), *[(form, 1, entry_id) for form in sorted(forms)]])

        if db.execute('SELECT count(*) FROM entry').fetchone()[0] < 130_000:
            raise ValueError('The Wordnet database is incomplete')
        if db.execute('PRAGMA quick_check').fetchone()[0] != 'ok':
            raise ValueError('The Wordnet database failed validation')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, help='Previously downloaded original XML gzip')
    args = parser.parse_args()
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=OUTPUT.parent.parent) as temp:
        work = Path(temp)
        source = args.source or work / 'source.xml.gz'
        if not args.source:
            with urlopen(SOURCE, timeout=30) as response, source.open('wb') as file:
                shutil.copyfileobj(response, file)
        with source.open('rb') as file:
            if hashlib.file_digest(file, 'sha256').hexdigest() != SOURCE_SHA256:
                raise ValueError('Wordnet source checksum mismatch')

        database = work / 'wordnet.db'
        make_database(source, database)
        database.replace(OUTPUT)
    print(f'{OUTPUT.name}: {OUTPUT.stat().st_size:,} bytes')


if __name__ == '__main__':
    main()
