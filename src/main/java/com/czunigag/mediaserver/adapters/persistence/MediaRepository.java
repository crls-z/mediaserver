package com.czunigag.mediaserver.adapters.persistence;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface MediaRepository extends JpaRepository<MediaEntity, Long> {
  Optional<MediaEntity> findByPath(String path);
  List<MediaEntity> findByMovie_Id(Long movieId);
}
