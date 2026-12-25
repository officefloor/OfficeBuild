#!/usr/bin/env python3
"""Checks what a release depends on for known flaws, CVEs, before it goes out.

  .github/known-flaws.py <Maven dependency list or pnpm-lock.yaml>...

A Maven list is made by:

  mvn -f <pom> dependency:list -DincludeScope=runtime -DoutputFile=<file> -DappendOutput=true

Asks OSV, https://osv.dev, which holds GitHub's advisories, telling it only the
names and versions of public packages. A flaw that is high or critical, or whose
severity is not known, fails the release. Any lesser one is only shown.

A flaw that can not harm an application is accepted in .github/known-flaws.txt,
one on a line, its identifier then why. One no longer found is named, to remove.

The same in OfficeCloud, OfficeAuthentication, OfficeTemplate and OfficeBuild.
"""

import json
import pathlib
import re
import sys
import time
import urllib.request

OSV = "https://api.osv.dev/v1/"
ACCEPTED = pathlib.Path(__file__).with_name("known-flaws.txt")
LESSER = ("LOW", "MODERATE")


def packages(file):
	"""Reads the packages, each its ecosystem, name and version."""
	text = pathlib.Path(file).read_text()
	if file.endswith("pnpm-lock.yaml"):
		# pnpm writes two documents, its own packages first, each with a section
		sections = re.findall(r"^packages:\n(.*?)(?=^\S|\Z)", text, re.M | re.S)
		found = re.findall(r"^  '?((?:@[^/\s']+/)?[^@\s']+)@([^:'()\s]+)'?:$", "".join(sections), re.M)
		found = {("npm", name, version) for name, version in found if not name.startswith("@officefloor/")}
	else:
		found = set()
		for line in text.splitlines():
			# group:artifact:type[:classifier]:version:scope
			match = re.match(r"\s+([\w.\-]+):([\w.\-]+):[\w\-]+(?::[\w.\-]+)?:([\w.\-]+):(?:compile|runtime)\b", line)
			if match and not match.group(1).startswith("net.officefloor"):
				found.add(("Maven", f"{match.group(1)}:{match.group(2)}", match.group(3)))
	if not found:
		sys.exit(f"No packages found in {file}, so it was not checked")
	return found


def ask(path, body=None):
	"""Asks OSV, trying again a few times, as it may be busy."""
	for attempt in range(4):
		try:
			request = urllib.request.Request(OSV + path, data=json.dumps(body).encode() if body else None)
			with urllib.request.urlopen(request, timeout=30) as response:
				return json.load(response)
		except OSError as failure:
			if attempt == 3:
				sys.exit(f"OSV did not answer, so nothing was checked: {failure}")
			time.sleep(5 * (attempt + 1))


def main(files):
	found = sorted(set().union(*(packages(file) for file in files)))
	accepted = {}
	if ACCEPTED.exists():
		for line in ACCEPTED.read_text().splitlines():
			if line.strip() and not line.startswith("#"):
				identifier, _, why = line.partition(" ")
				accepted[identifier] = why.strip()

	# Which flaws each package has, a page at a time
	flaws = {}
	queries = [{"package": {"ecosystem": e, "name": n}, "version": v} for e, n, v in found]
	asked = list(zip(found, queries))
	while asked:
		batch, asked = asked[:500], asked[500:]
		results = ask("querybatch", {"queries": [query for _, query in batch]})["results"]
		for (package, query), result in zip(batch, results, strict=True):
			for flaw in result.get("vulns", []):
				flaws.setdefault(flaw["id"], set()).add(package)
			if result.get("next_page_token"):
				asked.append((package, {**query, "page_token": result["next_page_token"]}))

	serious = 0
	used = set()
	for identifier in sorted(flaws):
		flaw = ask("vulns/" + identifier)
		if flaw.get("withdrawn"):
			continue
		severity = flaw.get("database_specific", {}).get("severity", "UNKNOWN").upper()
		names = {identifier, *flaw.get("aliases", [])}
		known = names & accepted.keys()
		used |= known
		if known:
			says = "accepted, " + accepted[min(known)]
		elif severity in LESSER:
			says = "shown only"
		else:
			says = "MUST BE FIXED"
			serious += 1
		fixed = sorted({event["fixed"] for affected in flaw.get("affected", []) for span in affected.get("ranges", [])
				for event in span.get("events", []) if "fixed" in event})
		for _, name, version in sorted(flaws[identifier]):
			print(f"{severity} {identifier} {name} {version}: {flaw.get('summary', '')} "
				f"[fixed in {', '.join(fixed) or 'none'}] {says}")

	for identifier in sorted(accepted.keys() - used):
		print(f"{identifier} is accepted, but no longer found. Remove it from {ACCEPTED.name}")
	print(f"{len(found)} packages checked, {len(flaws)} flaws known, {serious} to be fixed before releasing")
	return 1 if serious else 0


if __name__ == "__main__":
	if len(sys.argv) < 2:
		sys.exit("Usage: known-flaws.py <Maven dependency list or pnpm-lock.yaml>...")
	sys.exit(main(sys.argv[1:]))
