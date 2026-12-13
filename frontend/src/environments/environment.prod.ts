// Production / dev-cluster environment — Keycloak auth is active.
export const environment = {
  production: true,
  keycloak: {
    url: 'https://keycloak.example.com',
    realm: 'orbit',
    clientId: 'orbit-frontend'
  }
};
