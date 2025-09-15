create table movie (
  id bigserial primary key,
  title text not null,
  year int,
  overview text,
  poster_url text,
  created_at timestamptz default now()
);

create table media (
  id bigserial primary key,
  movie_id bigint not null references movie(id) on delete cascade,
  path text not null,
  container text,
  v_codec text,
  a_codec text,
  width int,
  height int,
  duration_sec int,
  size_bytes bigint,
  hls_master text,   -- path to master.m3u8 (if generated)
  unique (path)
);