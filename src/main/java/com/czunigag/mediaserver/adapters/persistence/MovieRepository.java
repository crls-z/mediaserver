package com.czunigag.mediaserver.adapters.persistence;

import java.util.List; 

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MovieRepository extends JpaRepository<MovieEntity, Long> {
  @Query("select m from MovieEntity m where lower(m.title) like lower(concat('%', :q, '%'))")
  List<MovieEntity> search(@Param("q") String q);
}