package org.etsi.osl.controllers.tmf915.repo;

import org.etsi.osl.controllers.tmf915.model.AllowedDockerHost;
import org.springframework.data.repository.ListCrudRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AllowedDockerHostRepository extends ListCrudRepository<AllowedDockerHost, String> {

    boolean existsByHost(String host);

    List<AllowedDockerHost> findAllByOrderByAddedAtAsc();
}
