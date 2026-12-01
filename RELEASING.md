# Releasing the Anka Build Plugin

Releases run from `master`. The release job commits the release version, tags `anka-build-X.Y.Z`, then commits the next `-SNAPSHOT` on `master`.

1. PR into master (so Jenkins' CI runs)
2. Check the PR changes page and look for missing test coverage, warnings, etc, and fix them
3. Check the PR CI and be sure it's all green
4. Confirm `pom.xml` on master is `X.Y.Z-SNAPSHOT` for the version you are releasing. The previous release already set this. Change it only when you need a different version.
5. Run https://VEERTUJENKINS/view/jenkins/job/plugin-jenkins-build/ (auto runs usually)
6. Run https://VEERTUJENKINS/view/jenkins/job/cloud-integration-jenkins/ against the new build you just did
7. If it passes, release from master: https://VEERTUJENKINS/view/jenkins/job/plugin-jenkins-release
8. Download the artifact HPI (in the plugin-jenkins-release job)
9. Create a release in Github manually (tag `anka-build-X.Y.Z` should already exist)
