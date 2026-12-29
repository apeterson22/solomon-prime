"""Synchronize an explicit issue allowlist. Run from one trusted host."""
import argparse
import json
import subprocess

OWNER = "apeterson22"
REPO = "solomon-prime"
TITLE = "SolomonPrime Engineering"
BASE = f"https://github.com/{OWNER}/{REPO}"


def gh(*args):
    return subprocess.check_output(["gh", *args], text=True, timeout=60).strip()


def sync(numbers, apply=False):
    if not numbers or any(type(n) != int or n <= 0 for n in numbers):
        raise ValueError("invalid issue list")
    query = """query($owner:String!, $repo:String!) {
      repository(owner:$owner,name:$repo) {
        projectsV2(first:100) {pageInfo{hasNextPage} nodes{number title closed owner{... on User{login} ... on Organization{login}}}}
      }
    }"""
    data = json.loads(gh("api", "graphql", "-f", "query="+query,
                         "-f", "owner="+OWNER, "-f", "repo="+REPO))
    projects = data["data"]["repository"]["projectsV2"]
    if projects["pageInfo"]["hasNextPage"]:
        raise RuntimeError("Review linked projects manually")
    linked = [p for p in projects["nodes"] if not p["closed"]]
    matches = [p for p in linked if p["title"] == TITLE]
    if not matches and linked:
        matches = linked
    if not matches:
        inventory = json.loads(gh("project", "list", "--owner", OWNER,
                                  "--limit", "1000", "--format", "json"))
        if len(inventory["projects"]) >= 1000:
            raise RuntimeError("Check full inventory before creating a project")
        matches = [p for p in inventory["projects"] if p["title"] == TITLE]
    if len(matches) > 1 or (matches and matches[0]["owner"]["login"] != OWNER):
        raise RuntimeError("Ambiguous project ownership or selection")
    for n in set(numbers):
        issue = json.loads(gh("issue", "view", str(n), "-R", OWNER+"/"+REPO,
                              "--json", "url,state"))
        if issue["url"] != f"{BASE}/issues/{n}":
            raise RuntimeError("Unexpected issue target")
    print("Project", matches[0]["number"] if matches else "create private", "issues", numbers)
    if not apply:
        return
    project = matches[0] if matches else json.loads(gh(
        "project", "create", "--owner", OWNER, "--title", TITLE, "--format", "json"))
    number = str(project["number"])
    if not matches:
        gh("project", "edit", number, "--owner", OWNER, "--visibility", "PRIVATE")
    if not linked:
        gh("project", "link", number, "--owner", OWNER, "--repo", REPO)
    for n in sorted(set(numbers)):
        item = json.loads(gh("project", "item-add", number, "--owner", OWNER,
                             "--url", f"{BASE}/issues/{n}", "--format", "json"))
        if not item.get("id"):
            raise RuntimeError(f"Unconfirmed item {n}")
        print(f"Verified #{n}", item["id"])
    print(f"https://github.com/users/{OWNER}/projects/{number}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("issues", nargs="*", type=int, default=list(range(8, 14)))
    args = parser.parse_args()
    sync(args.issues, args.apply)
