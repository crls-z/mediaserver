package com.czunigag.mediaserver.adapters.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity; 
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Entity 
@Table(name="media") 
@Getter 
@Setter
public class MediaEntity {
    
  @Id 
  @GeneratedValue(strategy = GenerationType.IDENTITY) 
  Long id;
  @ManyToOne(fetch=FetchType.LAZY) 
  @JoinColumn(name="movie_id")
  MovieEntity movie;
  @Column(nullable=false) 
  String path;
  String container; 
  String vCodec; 
  String aCodec;
  Integer width; 
  Integer height; 
  Integer durationSec; 
  Long sizeBytes;
  // e.g., D:/HLS_OUT/Inception_2010/master.m3u8
  String hlsMaster;
}
