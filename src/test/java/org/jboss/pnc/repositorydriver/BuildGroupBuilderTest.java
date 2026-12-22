package org.jboss.pnc.repositorydriver;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

import java.util.ArrayList;
import java.util.List;

import jakarta.inject.Inject;

import org.commonjava.indy.client.core.Indy;
import org.commonjava.indy.client.core.IndyClientException;
import org.commonjava.indy.client.core.module.IndyStoresClientModule;
import org.commonjava.indy.model.core.Group;
import org.commonjava.indy.model.core.RemoteRepository;
import org.commonjava.indy.model.core.StoreKey;
import org.commonjava.indy.model.core.dto.StoreListingDTO;
import org.commonjava.indy.pkg.maven.model.MavenPackageTypeDescriptor;
import org.jboss.pnc.api.enums.BuildCategory;
import org.jboss.pnc.api.enums.BuildType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.quarkus.test.junit.QuarkusTest;

/**
 * @author <a href="mailto:matejonnet@gmail.com">Matej Lazar</a>
 */
@QuarkusTest
public class BuildGroupBuilderTest {

    @Inject
    Configuration configuration;

    @Test
    public void shouldAddExtraRepositoryToBuildGroup() throws IndyClientException {

        IndyStoresClientModule indyStore = Mockito.mock(IndyStoresClientModule.class);
        Mockito.when(indyStore.exists(any())).thenReturn(false);
        StoreListingDTO<RemoteRepository> storeListing = new StoreListingDTO<>();
        Mockito.when(indyStore.listRemoteRepositories(any())).thenReturn(storeListing);
        Mockito.when(indyStore.create(any(), anyString(), any())).thenReturn(null);

        Indy indy = Mockito.mock(Indy.class);
        Mockito.when(indy.stores()).thenReturn(indyStore);

        List<String> repositories = new ArrayList<>();
        repositories.add("http://test.com/maven");
        repositories.add("invalid url"); // should not be added
        Group buildGroup = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-X")
                .addExtraConstituents(repositories)
                .build();

        Assertions.assertEquals(1, buildGroup.getConstituents().size());
        StoreKey storeKey = buildGroup.getConstituents().stream().findAny().get();
        Assertions.assertEquals("i-test-com", storeKey.getName());
    }

    @Test
    public void shouldPutConfiguredRemoteAfterOtherConstituents() throws IndyClientException {
        Indy indy = indyWithRemotes(new StoreListingDTO<>());

        Group persistent = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-X")
                .addGlobalConstituents(BuildType.MVN, BuildCategory.SERVICE, false)
                .build();
        Assertions.assertEquals(
                List.of("central", "service-group", "i-mirror-example-com"),
                persistent.getConstituents().stream().map(StoreKey::getName).toList());

        Group temporary = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-Y")
                .addGlobalConstituents(BuildType.MVN, BuildCategory.SERVICE, true)
                .build();
        Assertions.assertEquals(
                List.of("central", "service-temp-group", "i-mirror-example-com"),
                temporary.getConstituents().stream().map(StoreKey::getName).toList());
    }

    @Test
    public void shouldPutConfiguredRemoteAfterGradlePlugins() throws IndyClientException {
        Indy indy = indyWithRemotes(new StoreListingDTO<>());

        Group group = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-X")
                .addGlobalConstituents(BuildType.GRADLE, BuildCategory.SERVICE, false)
                .build();

        Assertions.assertEquals(
                List.of("central", "service-group", "gradle-plugins", "i-mirror-example-com"),
                group.getConstituents().stream().map(StoreKey::getName).toList());
    }

    @Test
    public void shouldReuseExistingRemoteWithSameUrl() throws IndyClientException {
        RemoteRepository existing = new RemoteRepository(
                MavenPackageTypeDescriptor.MAVEN_PKG_KEY,
                "i-central-mirror",
                "https://mirror.example.com/maven-central/");
        StoreListingDTO<RemoteRepository> listing = new StoreListingDTO<>(List.of(existing));
        Indy indy = indyWithRemotes(listing);

        Group group = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-X")
                .addGlobalConstituents(BuildType.MVN, BuildCategory.SERVICE, false)
                // same URL requested as extra repository: no second remote, no duplicate constituent
                .addExtraConstituents(List.of("https://mirror.example.com/maven-central/"))
                .build();

        Assertions.assertEquals(
                List.of("central", "service-group", "i-central-mirror"),
                group.getConstituents().stream().map(StoreKey::getName).toList());
        Mockito.verify(indy.stores(), Mockito.never()).create(any(), anyString(), any());
    }

    @Test
    public void shouldReuseExistingRemoteIgnoringTrailingSlash() throws IndyClientException {
        RemoteRepository existing = new RemoteRepository(
                MavenPackageTypeDescriptor.MAVEN_PKG_KEY,
                "i-central-mirror",
                "https://mirror.example.com/maven-central");
        Indy indy = indyWithRemotes(new StoreListingDTO<>(List.of(existing)));

        Group group = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-X")
                .addGlobalConstituents(BuildType.MVN, BuildCategory.SERVICE, false)
                .build();

        Assertions.assertEquals(
                List.of("central", "service-group", "i-central-mirror"),
                group.getConstituents().stream().map(StoreKey::getName).toList());
        Mockito.verify(indy.stores(), Mockito.never()).create(any(), anyString(), any());
    }

    @Test
    public void shouldNotAddRemotesForCategoryWithoutRemoteUrls() throws IndyClientException {
        Indy indy = indyWithRemotes(new StoreListingDTO<>());

        Group group = BuildGroupBuilder
                .builder(configuration, indy, MavenPackageTypeDescriptor.MAVEN_PKG_KEY, "build-X")
                .addGlobalConstituents(BuildType.MVN, BuildCategory.STANDARD, false)
                .build();

        Assertions.assertEquals(
                List.of("central", "constituent-group"),
                group.getConstituents().stream().map(StoreKey::getName).toList());
        Mockito.verify(indy.stores(), Mockito.never()).listRemoteRepositories(any());
    }

    private static Indy indyWithRemotes(StoreListingDTO<RemoteRepository> listing) throws IndyClientException {
        IndyStoresClientModule indyStore = Mockito.mock(IndyStoresClientModule.class);
        Mockito.when(indyStore.exists(any())).thenReturn(false);
        Mockito.when(indyStore.listRemoteRepositories(any())).thenReturn(listing);
        Mockito.when(indyStore.create(any(), anyString(), any())).thenReturn(null);
        Indy indy = Mockito.mock(Indy.class);
        Mockito.when(indy.stores()).thenReturn(indyStore);
        return indy;
    }
}
