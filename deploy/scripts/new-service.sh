#!/usr/bin/env bash
# Makes a new service from services/_template (PLT-01): copies the folder and puts the name in
# every place it appears (folder, Java package and class, application.yml, chart, README).
#
#   deploy/scripts/new-service.sh <name>        e.g.  deploy/scripts/new-service.sh billing
#
# The new services/<name> folder joins the root Gradle build by itself (settings.gradle.kts).
set -euo pipefail

name="${1:-}"
if [[ ! "$name" =~ ^[a-z][a-z0-9]*(-[a-z0-9]+)*$ ]]; then
  echo "Usage: $0 <name>   (lower case letters, digits and hyphens, e.g. billing or video-index)" >&2
  exit 1
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
src="$root/services/_template"
dest="$root/services/$name"
if [[ -e "$dest" ]]; then
  echo "$dest already exists" >&2
  exit 1
fi

package="${name//-/}"                       # Java package: video-index -> videoindex
db="${name//-/_}"                           # database and user: video-index -> video_index
pascal="$(echo "$name" | sed -E 's/(^|-)([a-z0-9])/\U\2/g')"   # VideoIndex

cp -R "$src" "$dest"
rm -rf "$dest/build" "$dest/chart/charts" "$dest/chart/Chart.lock"

# Every file of the template's package moves, not only the ones named here: a test the template gains later
# (MigrationUpgradeTest, PLT-09) comes along too. Template<X>.java becomes <Pascal><X>.java.
for set in main test; do
  from="$dest/src/$set/java/com/sparta/template"
  to="$dest/src/$set/java/com/sparta/$package"
  [[ -d "$from" ]] || continue
  mkdir -p "$to"
  for file in "$from"/*; do
    base="$(basename "$file")"
    mv "$file" "$to/${base/#Template/$pascal}"
  done
  rmdir "$from"
done

find "$dest" -type f \( -name '*.java' -o -name '*.kts' -o -name '*.yml' -o -name '*.yaml' -o -name '*.md' \) -print0 |
  while IFS= read -r -d '' file; do
    sed -i \
      -e "s/com\.sparta\.template/com.sparta.$package/g" \
      -e "s/TemplateApplication/${pascal}Application/g" \
      -e "s/_template/$name/g" \
      -e "s/template_app/${db}_app/g" \
      -e "s#sparta/template#sparta/$name#g" \
      -e "s#localhost:5432/template#localhost:5432/$db#g" \
      -e "s/^\( *\)name: template$/\1name: $name/" \
      -e "s/SPARTA template service/SPARTA $name service/g" \
      -e "s/sparta\.template/sparta.$package/g" \
      -e "s/install template /install $name /g" \
      -e "s/withDatabaseName(\"template\")/withDatabaseName(\"$db\")/g" \
      "$file"
  done
sed -i -e "s/^  name: $name$/  name: $db/" "$dest/chart/values.yaml"   # values.database.name uses _ not -

echo "Created services/$name/. Next: fill in its README.md, add its migrations to src/main/resources/db/migration."
echo
echo "Its pipeline needs no setup: ci.yml finds every service and runs it when its folder, a library it uses or"
echo "its specs change (deploy/ci/affected-services.py, PLT-09)."
