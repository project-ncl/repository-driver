package org.jboss.pnc.repositorydriver;

import static org.jboss.pnc.repositorydriver.Driver.GRADLE_PLUGINS_REPO;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.commonjava.indy.client.core.Indy;
import org.commonjava.indy.client.core.IndyClientException;
import org.commonjava.indy.model.core.Group;
import org.commonjava.indy.model.core.RemoteRepository;
import org.commonjava.indy.model.core.StoreKey;
import org.commonjava.indy.model.core.StoreType;
import org.commonjava.indy.model.core.dto.StoreListingDTO;
import org.jboss.pnc.api.enums.BuildCategory;
import org.jboss.pnc.api.enums.BuildType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import lombok.Builder;
import lombok.Getter;

/**
 * @author <a href="mailto:matejonnet@gmail.com">Matej Lazar</a>
 */
public class BuildGroupBuilder {

    private static final Logger userLog = LoggerFactory.getLogger("org.jboss.pnc._userlog_.repository-driver");

    private Configuration configuration;
    private Indy indy;
    private Group buildGroup;
    private String packageType;
    private String buildContentId;
    private StoreListingDTO<RemoteRepository> existingRemotes;
    private final Map<String, StoreKey> createdRemotes = new HashMap<>();

    // use #builder
    private BuildGroupBuilder() {
    }

    public static BuildGroupBuilder builder(
            Configuration configuration,
            Indy indy,
            String packageType,
            String buildContentId) {
        BuildGroupBuilder buildGroupBuilder = new BuildGroupBuilder();
        buildGroupBuilder.configuration = configuration;
        buildGroupBuilder.indy = indy;
        buildGroupBuilder.packageType = packageType;
        buildGroupBuilder.buildContentId = buildContentId;
        buildGroupBuilder.buildGroup = new Group(packageType, buildContentId);
        return buildGroupBuilder;
    }

    public BuildGroupBuilder withDescription(String description) {
        buildGroup.setDescription(description);
        return this;
    }

    public BuildGroupBuilder addConstituent(StoreKey storeKey) {
        buildGroup.addConstituent(storeKey);
        return this;
    }

    /**
     * Add the constituents that every build repository group should contain:
     * <ol>
     * <li>builds-untested (Group)</li>
     * <li>for temporary builds add also temporary-builds (Group)</li>
     * <li>shared-imports (Hosted Repo)</li>
     * <li>public (Group)</li>
     * <li>any build-type-specific repos</li>
     * </ol>
     * Remote URLs configured for the build category (remote-urls / temp-remote-urls) are added last, so they are
     * only asked when the other constituents (e.g. Maven Central) do not provide the content or fail (e.g. HTTP 429).
     *
     * @param buildType the build type
     */
    public BuildGroupBuilder addGlobalConstituents(
            BuildType buildType,
            BuildCategory buildCategory,
            boolean tempBuild) throws IndyClientException {
        // 1. global builds artifacts
        if (tempBuild) {
            for (String hostedTempConstituent : configuration.getBuildGroupConstituentsTempHosted(buildCategory)
                    .orElse(List.of())) {
                buildGroup.addConstituent(new StoreKey(packageType, StoreType.hosted, hostedTempConstituent));
            }
            for (String groupTempConstituent : configuration.getBuildGroupConstituentsTempGroup(buildCategory)
                    .orElse(List.of())) {
                buildGroup.addConstituent(new StoreKey(packageType, StoreType.group, groupTempConstituent));
            }
        } else {
            for (String hostedConstituent : configuration.getBuildGroupConstituentsHosted(buildCategory)
                    .orElse(List.of())) {
                buildGroup.addConstituent(new StoreKey(packageType, StoreType.hosted, hostedConstituent));
            }
            for (String groupConstituent : configuration.getBuildGroupConstituentsGroup(buildCategory)
                    .orElse(List.of())) {
                buildGroup.addConstituent(new StoreKey(packageType, StoreType.group, groupConstituent));
            }
        }

        // add build-type-specific constituents
        switch (buildType) {
            case GRADLE:
                buildGroup.addConstituent(StoreKey.fromString(GRADLE_PLUGINS_REPO));
                break;

            default:
                // no build-type-specific constituents for others
                break;
        }

        // fallback repos, e.g. mirrors of Maven Central
        addConfiguredRemotes(
                (tempBuild ? configuration.getBuildGroupConstituentsTempRemoteUrls(buildCategory)
                        : configuration.getBuildGroupConstituentsRemoteUrls(buildCategory)).orElse(List.of()));
        return this;
    }

    /**
     * Adds extra remote repositories to the build group that are requested for the particular build. For a Maven build
     * these are repositories defined in the root pom removed by PME by the adjust process.
     *
     * @param repositoryUrls the list of repositories to be added
     *
     * @throws IndyClientException in case of an issue when communicating with the repository manager
     */
    public BuildGroupBuilder addExtraConstituents(List<String> repositoryUrls) throws IndyClientException {
        if (repositoryUrls != null && !repositoryUrls.isEmpty()) {
            List<String> splittedRepos = new ArrayList<>();
            for (String repoToSplit : repositoryUrls) {
                if (!StringUtils.isEmpty(repoToSplit)) {
                    if (repoToSplit.contains("\\n")) {
                        for (String repoUrl : repoToSplit.split("\\\\n")) {
                            splittedRepos.add(repoUrl.trim());
                        }
                    } else {
                        splittedRepos.add(repoToSplit.trim());
                    }
                }
            }

            if (!splittedRepos.isEmpty()) {
                Set<ArtifactRepository> repositories = splittedRepos.stream()
                        .map(this::createArtifactRepository)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());

                for (ArtifactRepository repository : repositories) {
                    StoreKey remoteKey = findOrCreateRemote(
                            repository,
                            "from repository declaration removed by PME",
                            "Creating extra remote repository " + repository.getName() + " (" + repository.getId()
                                    + ") repo: " + buildContentId);
                    if (!buildGroup.getConstituents().contains(remoteKey)) {
                        buildGroup.addConstituent(remoteKey);
                    }
                }
            }
        }
        return this;
    }

    /**
     * Adds remote repositories configured for the build category (e.g. an internal Maven Central mirror). Unlike extra
     * repositories, they are part of every build group of the category.
     */
    private void addConfiguredRemotes(List<String> repositoryUrls) throws IndyClientException {
        for (String url : repositoryUrls) {
            if (StringUtils.isBlank(url)) {
                continue;
            }
            ArtifactRepository repository = createArtifactRepository(url.trim());
            if (repository == null) {
                continue;
            }
            StoreKey remoteKey = findOrCreateRemote(
                    repository,
                    "from repository-driver build category configuration",
                    "Creating configured remote repository " + repository.getUrl() + " repo: " + buildContentId);
            if (!buildGroup.getConstituents().contains(remoteKey)) {
                buildGroup.addConstituent(remoteKey);
            }
        }
    }

    /**
     * Reuses the remote repository with the same URL (ignoring a trailing slash) or creates a new "i-" prefixed one.
     */
    private StoreKey findOrCreateRemote(ArtifactRepository repository, String origin, String changelog)
            throws IndyClientException {
        StoreKey created = createdRemotes.get(normalizeUrl(repository.getUrl()));
        if (created != null) {
            return created;
        }
        if (existingRemotes == null) {
            existingRemotes = indy.stores().listRemoteRepositories(packageType);
        }
        if (existingRemotes != null && existingRemotes.getItems() != null) {
            for (RemoteRepository existingRepo : existingRemotes) {
                if (StringUtils.equals(normalizeUrl(existingRepo.getUrl()), normalizeUrl(repository.getUrl()))) {
                    return existingRepo.getKey();
                }
            }
        }

        // this is basically an implied repo, so using the same prefix "i-"
        String remoteName = "i-" + convertIllegalCharacters(repository.getId());

        // find a free repository ID for the newly created repo
        StoreKey remoteKey = new StoreKey(packageType, StoreType.remote, remoteName);
        int i = 2;
        while (indy.stores().exists(remoteKey)) {
            remoteKey = new StoreKey(packageType, StoreType.remote, remoteName + "-" + i++);
        }

        RemoteRepository remoteRepo = new RemoteRepository(packageType, remoteKey.getName(), repository.getUrl());
        remoteRepo.setAllowReleases(repository.getReleases());
        remoteRepo.setAllowSnapshots(repository.getSnapshots());
        remoteRepo.setDescription(
                "Implicitly created " + packageType + " repo for: " + repository.getName() + " ("
                        + repository.getId() + ") " + origin + " (repo: " + buildContentId + ")");
        indy.stores().create(remoteRepo, changelog, RemoteRepository.class);
        createdRemotes.put(normalizeUrl(repository.getUrl()), remoteKey);
        return remoteKey;
    }

    /**
     * Add metadata to the build group
     *
     * @param key key of metadata
     * @param value value of metadata
     * @return
     */
    public BuildGroupBuilder addMetadata(String key, String value) {
        buildGroup.setMetadata(key, value);
        return this;
    }

    private ArtifactRepository createArtifactRepository(String url) {
        ArtifactRepository result = null;
        URI uri = null;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            userLog.warn("Malformed repository URL entered: {}. Skipping!", url);
        }

        if (uri != null) {
            String host = uri.getHost();
            if (host == null) {
                userLog.warn("No host in repository URL entered: {}. Skipping!", url);
            } else {
                String id = host.replaceAll("\\.", "-");
                result = ArtifactRepository.builder().id(id).name(id).url(url).releases(true).snapshots(false).build();
            }
        }

        return result;
    }

    private static String normalizeUrl(String url) {
        return StringUtils.removeEnd(StringUtils.trimToEmpty(url), "/");
    }

    public Group build() {
        return buildGroup;
    }

    /**
     * Converts characters in a given string considered as illegal by Indy to underscores.
     *
     * @param name repository name
     * @return string with converted characters
     */
    private String convertIllegalCharacters(String name) {
        char[] result = new char[name.length()];
        for (int i = 0; i < name.length(); i++) {
            char checkedChar = name.charAt(i);
            if (Character.isLetterOrDigit(checkedChar) || checkedChar == '+' || checkedChar == '-'
                    || checkedChar == '.') {
                result[i] = checkedChar;
            } else {
                result[i] = '_';
            }
        }
        return String.valueOf(result);
    }

    @Getter
    @Builder(builderClassName = "Builder")
    public static class ArtifactRepository {

        String id;

        String name;

        String url;

        Boolean releases;

        Boolean snapshots;

    }
}
