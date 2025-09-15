package com.czunigag.mediaserver.adapters.persistence;

import java.time.OffsetDateTime;
import java.util.ArrayList; 
import java.util.List;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Entity 
@Table(name="movie") 
@Getter 
@Setter
public class MovieEntity {

  @Id 
  @GeneratedValue(strategy = GenerationType.IDENTITY) 
  Long id;
  String title; 
  Integer year;
  @Column(columnDefinition="text") 
  String overview;
  String posterUrl;
  @Column(columnDefinition="timestamp with time zone")
  OffsetDateTime createdAt = OffsetDateTime.now();
  @OneToMany(mappedBy="movie", cascade=CascadeType.ALL, orphanRemoval=true)
  List<MediaEntity> media = new ArrayList<>();
}