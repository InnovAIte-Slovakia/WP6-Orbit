// Local development environment — Keycloak auth is disabled (url is empty).
// Set url to the real Keycloak server to enable auth locally if needed.
export const environment = {
  production: false,
  keycloak: {
    url: '',              // empty string = skip Keycloak initialisation
    realm: 'orbit',
    clientId: 'orbit-frontend'
  }
};
