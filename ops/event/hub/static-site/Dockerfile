# A GitHub Pages (Jekyll) site built once and served offline by nginx: GTFOBins and LOLBAS.
FROM ruby:3.3.10-bookworm AS build
ARG REPO
ARG REF
RUN git init -q /src && git -C /src fetch -q --depth 1 "https://github.com/${REPO}" "${REF}" \
 && git -C /src checkout -q FETCH_HEAD
WORKDIR /src
RUN bundle install --quiet && JEKYLL_ENV=production bundle exec jekyll build -q -d /site

FROM nginx:1.30.9-alpine
COPY --from=build /site /usr/share/nginx/html
